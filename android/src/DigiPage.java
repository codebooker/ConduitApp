package local.relay.voice;

import android.content.SharedPreferences;
import android.widget.EditText;
import android.app.AlertDialog;
import org.json.JSONObject;

final class DigiPage {
    final SettingsPage owner;
    final Main m;
    final String call;
    final SharedPreferences p;
    DigiPage(SettingsPage owner){
        this.owner=owner;m=owner.m;call=m.station();p=prefs(m);
    }
    static SharedPreferences prefs(Main m){return m.getSharedPreferences("digiqsl",0);}
    static boolean connected(Main m){return prefs(m).contains("key."+m.station());}
    static boolean enabled(Main m){return connected(m)&&prefs(m).getBoolean("log."+m.station(),false);}
    static String summary(Main m){return enabled(m)?prefs(m).getBoolean("card."+m.station(),false)?"Log and request cards":"Log only":connected(m)?"Connected":"Set up token";}
    void scan(){
        if(!owner.isShowing()||m.isDestroyed()||m.scanner!=null)return;
        if(m.checkSelfPermission(android.Manifest.permission.CAMERA)!=0){
            m.digiScan=this;m.requestPermissions(new String[]{android.Manifest.permission.CAMERA},485);return;
        }
        m.scanner=new PairScanner(this);m.scanner.show();
    }
    void show(){show("");}
    void show(String scanned){
        if(!owner.isShowing()||!call.equals(m.station()))return;
        WrlPage.Card d=new WrlPage(owner).new Card("DigiQSL");
        d.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        d.note("Premium or Founder required. Save a card with your own picture on DigiQSL before enabling card requests.",m.muted);
        if(!Contact.valid(call))d.note("Set your station call sign first.",m.white);
        else if(!connected(m)){
            d.note("Scan the private code from Conduit on desktop or paste your personal token for "+call+".",m.white);
            d.action("Scan DigiQSL token",m.card,m.mint,this::scan);
            EditText key=m.loginField(d.body,"API token","Paste token",129);
            key.setSaveEnabled(false);key.setText(scanned);
            d.action("Check and save",m.mint,m.base,()->{
                String value=key.getText().toString().trim();key.setText("");
                if(!DigiQsl.valid(value)){m.journal.toast("Check the API token");show();return;}
                DigiQsl.worker.execute(()->{
                    try{
                        DigiQsl.check(DigiQsl.live(value),call);
                        String sealed=WrlSync.seal(value,"DigiQSL/"+call);
                        m.runOnUiThread(()->{
                            if(m.isDestroyed()||!call.equals(m.station())||connected(m))return;
                            p.edit().putString("key."+call,sealed).remove("log."+call).remove("card."+call).apply();
                            changed();show();
                        });
                    }catch(Exception e){m.runOnUiThread(()->{if(!m.isDestroyed())m.journal.toast(DigiQsl.error(e));});}
                });
            });
        }else{
            boolean log=enabled(m),cards=p.getBoolean("card."+call,false);
            d.note("Connected as "+call+". These options apply to new contacts you log on Home.",m.white);
            d.action("Log to DigiQSL   ·   "+(log?"On":"Off"),m.card,m.mint,()->{
                p.edit().putBoolean("log."+call,!log).remove("card."+call).apply();changed();show();
            });
            if(log)d.action("Automatically send a card   ·   "+(cards?"On":"Off"),m.card,m.mint,()->{
                p.edit().putBoolean("card."+call,!cards).apply();changed();show();
            });
            String rs=p.getString("rs."+call,DigiQsl.DEFAULT_RS);
            d.action("Default RS sent · "+(rs.isEmpty()?"Leave blank":rs),m.card,m.mint,()->{
                String[] values=DigiQsl.reports();
                new AlertDialog.Builder(m).setTitle("Voice report for new DigiQSL entries")
                    .setItems(values,(v,i)->{
                        p.edit().putString("rs."+call,i==0?"":values[i]).apply();show();
                    }).setNegativeButton("Cancel",(v,i)->show()).show();
            });
            d.action("Disconnect DigiQSL",m.card,m.white,()->new AlertDialog.Builder(m)
                .setMessage("Remove the DigiQSL token for "+call+"?").setNegativeButton("Cancel",null)
                .setPositiveButton("Remove",(v,i)->{p.edit().remove("key."+call).remove("rs."+call).remove("log."+call).remove("card."+call).apply();changed();}).show());
        }
        d.action("Done",m.card,m.white,()->{});d.open();
    }
    void changed(){owner.render();m.update();}
    static String status(Main m,JSONObject row){return prefs(m).getString(DigiQsl.receipt(row),"");}
    static void manual(Main m,JSONObject row){
        String id=prefs(m).getString("s"+DigiQsl.receipt(row),"");
        if(!id.isEmpty()){upload(m,row,false,id,false);return;}
        if(DigiQsl.needsBand(row)){
            String[] bands=DigiQsl.bands(),labels=new String[bands.length];
            for(int i=0;i<bands.length;i++)labels[i]=Bands.label(bands[i]);
            new AlertDialog.Builder(m).setTitle("Choose a band for "+row.optString("peer"))
                .setItems(labels,(v,i)->confirm(m,row,bands[i])).setNegativeButton("Cancel",null).show();
        }else confirm(m,row,null);
    }
    static void confirm(Main m,JSONObject row,String band){
        String note=band==null?"":"Save "+Bands.label(band)+" for this contact only. For internet contacts this is a placeholder.\n";
        new AlertDialog.Builder(m).setTitle("DigiQSL · "+row.optString("peer"))
            .setMessage(note+"Check uncertain uploads on DigiQSL before retrying.")
            .setNegativeButton("Cancel",null).setNeutralButton("Log only",(v,i)->submit(m,row,band,false))
            .setPositiveButton("Log and request card",(v,i)->submit(m,row,band,true)).show();
    }
    static void submit(Main m,JSONObject row,String band,boolean card){
        String id=row.optString("id");
        if(!connected(m)||!m.station().equals(row.optString("mine"))||!Journal.processing.add(id)){
            m.journal.toast("Contact busy or station changed");return;
        }
        try{
            JSONObject latest;
            synchronized(WrlSync.sending){
                latest=new JSONObject(m.journal.contacts.getString(id,"{}"));
                if(!DigiQsl.receipt(latest).equals(DigiQsl.receipt(row))||!latest.optBoolean("saved")
                        ||WrlSync.sending.contains(id)||QrzJob.queued(m,latest)){
                    m.journal.toast("Contact changed or busy. Reopen it and try again.");return;
                }
                if(band!=null){
                    latest=DigiQsl.withBand(latest,band);
                    DigiQsl.record(latest,m.station());
                    m.journal.contacts.edit().putString(id,latest.toString()).apply();
                }
            }
            upload(m,latest,card,"",false);
        }catch(Exception e){m.journal.toast("Check the saved contact before sending.");}
        finally{Journal.processing.remove(id);}
    }
    static final java.util.Set<String> pending=new java.util.HashSet<>();
    static void upload(Main m,JSONObject row,boolean card,String id,boolean auto){
        SharedPreferences p=prefs(m);
        String call=m.station(),key=p.getString("key."+call,""),k=DigiQsl.receipt(row);
        if(key.isEmpty()||!call.equals(row.optString("mine"))||(auto&&p.contains(k))||!pending.add(k))return;
        try{
            String adif=id.isEmpty()?DigiQsl.withReport(DigiQsl.record(row,call),p.getString("rs."+call,DigiQsl.DEFAULT_RS)):"";
            if(id.isEmpty())p.edit().putString(k,"Check DigiQSL before retrying").apply();
            DigiQsl.worker.execute(()->{
                try{
                    if(!key.equals(p.getString("key."+call,""))||auto&&(!p.getBoolean("log."+call,false)||card&&!p.getBoolean("card."+call,false)))throw new DigiQsl.Problem("Cancelled");
                    DigiQsl.Transport t=DigiQsl.live(WrlSync.open(key,"DigiQSL/"+call));
                    DigiQsl.Result result=id.isEmpty()?DigiQsl.submit(t,adif,card):DigiQsl.refresh(t,id);
                    p.edit().putString(k,result.label).putString("s"+k,result.id).apply();
                }catch(Exception e){
                    if(id.isEmpty())p.edit().putString(k,DigiQsl.error(e)).apply();
                    else {m.runOnUiThread(()->{pending.remove(k);if(!m.isDestroyed())m.journal.toast(DigiQsl.error(e));});return;}
                }
                m.runOnUiThread(()->{pending.remove(k);if(!m.isDestroyed()&&call.equals(m.station()))m.journal.toast("DigiQSL · "+p.getString(k,""));});
            });
        }catch(Exception e){pending.remove(k);p.edit().putString(k,DigiQsl.error(e)).apply();}
    }
}
