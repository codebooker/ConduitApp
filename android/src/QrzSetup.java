package local.relay.voice;

import android.app.Dialog;
import android.view.*;
import android.widget.*;

/** Check read-only access before replacing a station's encrypted key. */
final class QrzSetup extends Dialog {
    final SettingsPage settings;
    final Main m;
    final String station;
    final LinearLayout body;
    final ScrollView scroll;
    final TextView status;
    EditText input;
    boolean detail;
    int generation;

    static void open(SettingsPage settings){
        if(!Contact.valid(settings.m.station())){settings.j.toast("Set your station call sign first");return;}
        new QrzSetup(settings).show();
    }
    QrzSetup(SettingsPage page){
        super(page.m,android.R.style.Theme_Material_NoActionBar);
        settings=page;m=page.m;station=m.station();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);
        LinearLayout bar=m.box(true);bar.setPadding(d(12),d(6),d(12),d(6));
        Button back=m.button("‹ Back",m.card,m.mint);back.setMinHeight(d(50));back.setOnClickListener(v->onBackPressed());
        bar.addView(back);
        TextView title=page.text("QRZ access",22,m.white,true);title.setAccessibilityHeading(true);
        title.setGravity(Gravity.CENTER);title.setMaxLines(1);m.fit(title,14,22);
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));root.addView(bar);
        scroll=new ScrollView(m);body=page.col();body.setPadding(d(18),d(8),d(18),d(32));scroll.addView(body);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        status=page.text("",17,m.white,true);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(d(14),d(14),d(14),d(14));status.setBackground(m.shape(m.card,16));
        ScreenInsets.apply(root);setContentView(root);home("");
    }
    int d(int n){return m.dp(n);}
    void clear(){
        generation++;
        if(input!=null){input.getText().clear();input=null;}
    }
    @Override public void dismiss(){clear();super.dismiss();}
    @Override public void onBackPressed(){if(detail)home("");else dismiss();}
    void note(String text,int color){
        TextView label=settings.text(text,16,color,false);label.setPadding(0,d(10),0,d(6));body.addView(label,-1,-2);
    }
    void start(boolean sub,String text){
        clear();detail=sub;body.removeAllViews();scroll.scrollTo(0,0);
        note("Station  ·  "+station,m.mint);body.addView(status,-1,-2);
        status.setTextColor(m.white);status.setText(text);
    }
    void action(String title,int bg,int color,Runnable run){
        Button b=m.button(title,bg,color);b.setMinHeight(d(52));b.setPadding(d(12),d(12),d(12),d(12));
        b.setTextSize(17);b.setOnClickListener(v->run.run());
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=d(12);body.addView(b,lp);
    }
    void home(String message){
        if(!QrzKey.has(m,station)){edit(false);return;}
        start(false,message.isEmpty()?"Key saved on this device":message);
        note("Checking access uses your saved key. No contact is sent.",m.white);
        action("Check saved key",m.mint,m.base,()->check(""));
        action("Replace key",m.card,m.mint,()->edit(true));
        action("Forget key…",m.card,0xffffc183,this::forget);
        note("Direct uploads require a paid QRZ subscription.",m.muted);
    }
    void edit(boolean replace){
        start(replace,replace?"Replace the key for "+station+"?":"Connect your QRZ Logbook");
        note("Use the Logbook API key for "+station+" from QRZ Logbook settings. A paid subscription is required.",m.white);
        input=m.loginField(body,"Logbook API key","Include the dashes",129);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        note("Conduit checks access before saving your key encrypted on this device. No contact is sent.",m.muted);
        if(replace)note("Replacing the key turns off automatic uploads and cancels waiting entries. A failed check keeps your saved key.",0xffffc183);
        action(replace?"Check and replace":"Check and save",m.mint,m.base,()->{
            String value=input.getText().toString().trim();
            if(!value.matches("[A-Za-z0-9-]{12,100}")){input.requestFocus();input.setError("Enter the Logbook API key with dashes");return;}
            check(value);
        });
    }
    void forget(){
        String revision=QrzKey.revision(m,station);
        start(true,"Forget the key for "+station+"?");
        note("Automatic uploads will turn off and waiting entries will be canceled. An upload in progress may finish. Your contacts stay in Conduit.",m.white);
        action("Keep key",m.mint,m.base,()->home(""));
        action("Yes, forget key",m.card,0xffffad98,()->{
            if(!current(revision)){dismiss();return;}
            QrzKey.forget(m,station);settings.j.update();dismiss();settings.j.toast("QRZ key removed for "+station);
        });
    }
    boolean current(String revision){
        return isShowing()&&settings.isShowing()&&!m.isFinishing()&&!m.isDestroyed()&&
            station.equals(m.station())&&revision.equals(QrzKey.revision(m,station));
    }
    void check(String entered){
        boolean change=!entered.isEmpty(),saved=QrzKey.has(m,station);
        String revision=QrzKey.revision(m,station);
        start(saved,"Checking QRZ access…");
        int request=generation;
        note("Back cancels saving. No contact will be sent.",m.muted);
        Journal.network.execute(()->{
            String message;QrzKey.Sealed prepared=null;boolean ok=false;
            try{
                String key=change?entered:QrzKey.read(m,station);
                if(key.isEmpty())throw new IllegalStateException();
                Qrz.Reply reply=Qrz.status(key);
                if(change&&reply.access)prepared=QrzKey.seal(m,station,key);
                message=reply.message;ok=reply.access;
            }catch(java.io.IOException e){message="Could not reach QRZ. Check your connection and try again.";}
            catch(Exception e){message="Could not open or protect the key. Unlock your phone and try again.";}
            final String result=message;final QrzKey.Sealed value=prepared;final boolean verified=ok;
            m.runOnUiThread(()->{
                if(request!=generation||!current(revision))return;
                if(value!=null){
                    boolean stored=QrzKey.install(m,station,value);settings.j.update();
                    home(stored?"Access verified. Key saved for "+station+".":"Could not confirm storage. Check your key before uploading.");
                }else if(change){
                    edit(saved);status.setTextColor(0xffffc183);
                    status.setText(result+(saved?" Saved key unchanged.":" Key not saved."));
                }else{
                    home(result);if(!verified)status.setTextColor(0xffffc183);
                }
            });
        });
    }
}
