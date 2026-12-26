package local.relay.voice;

import android.content.SharedPreferences;
import android.widget.*;
import android.view.*;
import java.util.*;
import org.json.JSONObject;

final class WrlPage {
    final SettingsPage owner;
    class Card extends android.app.Dialog {
        final LinearLayout body=m.box(false);
        Card(String title){
            super(m,android.R.style.Theme_Material_Dialog_NoActionBar);
            getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            ScrollView sc=new ScrollView(m);sc.setBackground(m.shape(m.card,22));
            int pad=m.dp(20);body.setPadding(pad,pad,pad,pad);sc.addView(body);setContentView(sc);
            TextView t=m.label(title,23,m.white);t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            t.setGravity(Gravity.START);body.addView(t,-1,-2);
        }
        void note(String text,int color){
            TextView t=m.label(text,16,color);t.setGravity(Gravity.START);t.setPadding(0,m.dp(10),0,m.dp(10));body.addView(t,-1,-2);
        }
        void action(String title,int bg,int fg,Runnable fn){
            button(title,bg,fg).setOnClickListener(v->{dismiss();fn.run();});
        }
        Button button(String title,int bg,int fg){
            Button b=m.button(title,bg,fg);b.setMinHeight(m.dp(50));b.setTextSize(16);
            b.setPadding(m.dp(10),m.dp(10),m.dp(10),m.dp(10));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=m.dp(8);body.addView(b,lp);return b;
        }
        void open(){
            show();getWindow().setDimAmount(.72f);
            getWindow().setLayout(Math.min(m.dp(420),m.getResources().getDisplayMetrics().widthPixels-m.dp(32)),-2);
        }
    }

    final Main m;
    final SharedPreferences prefs;
    final String call;
    WrlPage(SettingsPage page){owner=page;m=page.m;prefs=WrlSync.prefs(m);call=m.station();}
    static String fromCode(String code){
        String prefix="CONDUIT-WRL1:";
        if(!code.startsWith(prefix))return "";
        String token=code.substring(prefix.length());
        return token.matches("wrl_live_[A-Za-z0-9._~+/=-]{3,1191}")?token:"";
    }
    void scan(){
        if(!owner.isShowing()||m.isDestroyed()||m.scanner!=null||prefs.contains("sealed"))return;
        if(m.checkSelfPermission(android.Manifest.permission.CAMERA)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
            m.wrlScan=this;m.requestPermissions(new String[]{android.Manifest.permission.CAMERA},484);return;
        }
        m.scanner=new PairScanner(this);m.scanner.show();
    }
    void scanned(String token){
        if(!m.visible||!call.equals(m.station()))return;
        Card d=new Card("WRL key scanned");
        d.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        d.note("Check your key with World Radio League and list available logbooks. No uploads.",m.white);
        d.action("Check access",m.mint,m.base,()->check(token));
        d.action("Cancel",m.card,m.white,()->{});d.open();
    }
    void show(){
        Card d=new Card("World Radio League");
        if(prefs.contains("sealed")){
            d.note(prefs.getString("call","")+" · "+WrlSync.status(m),m.white);
            if(WrlSync.enabled(m)){
                d.note("New contacts sync on save. Idle checks run about hourly. Sync now checks the whole logbook. Edits and deletions stay local.",m.muted);
                d.action("Sync now",m.mint,m.base,()->WrlSync.start(m,true,true));
                for(Map.Entry<String,?> entry:prefs.getAll().entrySet())if(entry.getKey().startsWith("conflict."))
                    d.note("Local only · "+entry.getValue()+"\nCheck this entry under Logbook → Review WRL.",0xffffc183);
                d.action("Review past contacts",m.card,m.mint,this::past);
            }else d.note("Switch back to that station to sync.",m.white);
            d.action("Disconnect WRL",m.card,m.white,()->{
                WrlSync.disconnect(prefs);WrlJob.stop(m);m.journal.toast("WRL disconnected. An active request may finish.");
            });
        }else if(!Contact.valid(call))d.note("Set your call sign first.",m.white);
        else{
            d.note("Use the same logbook on each phone. In WRL open Integrations → Developer API. Scan a private code from the Conduit WRL tool or paste your key.",m.white);
            d.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            d.action("Scan WRL key",m.card,m.mint,this::scan);
            EditText key=m.loginField(d.body,"WRL API key","Paste key",129);
            key.setSaveEnabled(false);key.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
            d.note("Check access reads your account and logbook list. No uploads yet.",m.muted);
            d.action("Check access",m.mint,m.base,()->{
                String token=key.getText().toString().trim();key.getText().clear();
                if(!token.matches("[A-Za-z0-9._~+/=-]{12,1200}")){m.journal.toast("Check your WRL API key.");return;}
                check(token);
            });
        }
        d.action("Close",m.card,m.muted,()->{});d.open();
    }
    void check(String token){
        Card progress=new Card("Checking WRL…");
        WrlApi.Transfer transfer=new WrlApi.Transfer();
        progress.setOnCancelListener(v->transfer.stop());progress.open();
        WrlSync.worker.execute(()->{
            try{
                WrlApi.Request api=WrlApi.paced(transfer,(path,data)->WrlApi.send(token,path,data,transfer));
                JSONObject me=api.send("me",null).getJSONObject("data");
                if(!"live".equals(me.getString("environment")))throw new java.io.IOException();
                Map<String,String> books=new LinkedHashMap<>();
                WrlApi.pages(api,"logbooks?limit=100",o->{
                    if(!o.optBoolean("isLocked"))books.put(UUID.fromString(o.getString("id")).toString(),o.getString("name"));
                });
                m.runOnUiThread(()->{
                    if(!progress.isShowing()||m.isDestroyed())return;
                    progress.dismiss();Card d=new Card("Choose a logbook");
                    d.note(books.isEmpty()?"Create an unlocked logbook in WRL first.":"A separate Conduit logbook makes internet contacts easy to find.",m.white);
                    for(Map.Entry<String,String> b:books.entrySet())
                        d.action(b.getValue(),m.card,m.mint,()->confirm(token,b.getKey(),b.getValue()));
                    d.action("Cancel",m.card,m.white,()->{});d.open();
                });
            }catch(Exception e){
                m.runOnUiThread(()->{if(progress.isShowing()){progress.dismiss();m.journal.toast(e instanceof WrlApi.Failure?e.getMessage():"Check your live WRL key and internet connection.");}});
            }
        });
    }
    void confirm(String token,String id,String name){
        Card d=new Card("Connect "+call+" to "+name+"?");
        d.note("Import Conduit internet contacts for this station. Send new saved internet contacts with both calls, UTC time, mode, destination and contact ID.",m.white);
        d.note("WRL requires band and frequency. Each entry uses 70 cm and 440 MHz as placeholders. WRL may count them in statistics or match other QSOs within 15 minutes. No recordings or drafts.",0xffffc183);
        d.action("Review one contact first",m.card,m.mint,()->reviewOne(token,id,name));
        d.action("Enable sync with placeholders",m.mint,m.base,()->{
            if(!call.equals(m.station())||prefs.contains("sealed"))return;
            try{
                String sealed=WrlSync.seal(token,call+"/"+id);
                prefs.edit().clear().putString("session",UUID.randomUUID().toString()).putString("call",call)
                    .putString("book",id).putString("name",name).putString("sealed",sealed).apply();
                WrlJob.schedule(m,false);WrlSync.start(m,true,true);
            }catch(Exception e){m.journal.toast("Could not protect the WRL key.");}
        });
        d.action("Cancel",m.card,m.white,()->{});d.open();
    }
    private void reviewOne(String token,String id,String name){
        Card progress=new Card("Finding latest contact…");progress.open();
        WrlSync.worker.execute(()->{
            JSONObject latest=null;
            for(JSONObject row:m.journal.list(m.journal.contacts))
                if(WrlContact.eligible(row,call)){latest=row;break;}
            final JSONObject row=latest;
            m.runOnUiThread(()->{
                if(!progress.isShowing()||m.isDestroyed())return;
                progress.dismiss();
                Card d=new Card("Check one contact");
                if(row==null)d.note("No saved internet contacts with call signs yet.",m.white);
                else{
                    d.note(call+" → "+row.optString("peer")+" · "+row.optString("target")+"\n"+
                        Contact.utc(row.optLong("time"),"yyyy-MM-dd HH:mm:ss")+" UTC",m.white);
                    d.note("Check "+name+" first. If missing, send this real entry with the contact ID and 70 cm / 440 MHz as placeholders. Read it back to verify. Automatic sync stays off.",m.muted);
                    d.action("Check and send if missing",m.mint,m.base,()->verifyOne(token,id,name,row));
                }
                d.action("Back",m.card,m.white,()->confirm(token,id,name));d.open();
            });
        });
    }
    private void verifyOne(String token,String id,String name,JSONObject row){
        Card progress=new Card("Verifying with WRL…");
        WrlApi.Transfer transfer=new WrlApi.Transfer();
        progress.setOnCancelListener(v->transfer.stop());progress.open();
        WrlSync.worker.execute(()->{
            String message;
            try{
                message=WrlApi.verifyOne(WrlApi.paced(transfer,(path,data)->{
                    if(transfer.stopped()||prefs.contains("sealed")||!call.equals(m.getSharedPreferences("identity",0).getString("call","")))
                        throw new java.io.IOException();
                    if(data!=null){
                        JSONObject current=new JSONObject(m.journal.contacts.getString(row.getString("id"),"{}"));
                        if(!WrlContact.eligible(current,call)||!WrlContact.same(row,current))
                            throw new WrlApi.Failure("The contact changed. Review it again.",0);
                    }
                    return WrlApi.send(token,path,data,transfer);
                }),row,id);
            }catch(Exception e){message=e instanceof WrlApi.Failure?e.getMessage():"Could not verify. Check WRL before retrying.";}
            final String result=message;
            m.runOnUiThread(()->{
                if(!progress.isShowing()||m.isDestroyed())return;
                progress.dismiss();Card d=new Card("World Radio League");
                d.note(result,m.white);d.note("Automatic sync is off.",m.muted);
                d.action("Review sync settings",m.card,m.mint,()->confirm(token,id,name));
                d.action("Close",m.card,m.white,()->{});d.open();
            });
        });
    }
    void past(){
        String session=prefs.getString("session","");
        Map<String,String> rows=new LinkedHashMap<>();
        for(JSONObject o:m.journal.list(m.journal.contacts))
            if(WrlContact.eligible(o,call))rows.put("send."+o.optString("id"),StationCopy.key(o));
        Card d=new Card("Check "+rows.size()+" saved contacts?");
        d.note("Compare with "+prefs.getString("name","")+" first. Send missing internet contacts using 70 cm / 440 MHz placeholders. WRL may group nearby contacts. Up to 20 uploads per check.",m.white);
        if(!rows.isEmpty())d.action("Check and send missing",m.mint,m.base,()->{
            if(!session.equals(prefs.getString("session",""))||!WrlSync.enabled(m))return;
            SharedPreferences.Editor editor=prefs.edit();rows.forEach((k,v)->editor.putString(k,v));editor.apply();WrlSync.start(m,true,true);
        });
        d.action("Cancel",m.card,m.white,()->{});d.open();
    }
}
