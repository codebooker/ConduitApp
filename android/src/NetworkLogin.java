package local.relay.voice;

import android.app.Dialog;
import android.view.*;
import android.widget.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** One protected window for network setup, replacement and removal. */
final class NetworkLogin extends Dialog {
    final Main m;
    final Login login;
    final boolean homebrew;
    final Destination.Network profile;
    final String name;
    final ScrollView scroll;
    final LinearLayout body;
    EditText key;
    boolean confirming;

    static void open(Main m,boolean homebrew){open(m,homebrew?Destination.Network.TGIF_NET:Destination.Network.BM);}
    static void open(Main m,Destination.Network profile){
        if(m.form!=null||m.master!=null||m.busy||m.held||m.switching||m.dial.active)return;
        NetworkLogin page=new NetworkLogin(m,profile);
        if(page.login.present())page.manage(false);
        else if(!page.edit())return;
        m.form=page;page.show();
    }
    NetworkLogin(Main ui,Destination.Network other){
        super(ui,android.R.style.Theme_Material_NoActionBar);
        m=ui;profile=other;homebrew=other!=Destination.Network.BM;login=m.logins.get(other);name=other.label;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);
        LinearLayout bar=m.box(true);bar.setPadding(d(12),d(6),d(12),d(6));
        Button cancel=m.button("Cancel",m.card,m.mint);cancel.setMinHeight(d(48));
        cancel.setOnClickListener(v->onBackPressed());bar.addView(cancel);
        TextView title=m.label(name,22,m.white);title.setAccessibilityHeading(true);
        title.setMaxLines(1);m.fit(title,13,22);bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        root.addView(bar);
        scroll=new ScrollView(m);body=m.box(false);body.setGravity(Gravity.START);
        body.setPadding(d(18),d(6),d(18),d(32));scroll.addView(body);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        ScreenInsets.apply(root);setContentView(root);
        setOnDismissListener(x->{if(key!=null)key.getText().clear();if(m.form==this)m.form=null;});
    }
    int d(int n){return m.dp(n);}
    public void onBackPressed(){if(confirming)manage(false);else dismiss();}
    void note(String text,int color){
        TextView t=m.label(text,16,color);t.setGravity(Gravity.START);t.setPadding(0,d(6),0,d(8));body.addView(t);
    }
    void action(String text,int color,Runnable run){
        Button button=m.button(text,color,m.base);button.setMinHeight(d(52));button.setPadding(d(8),d(10),d(8),d(10));
        button.setOnClickListener(v->run.run());
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=d(12);body.addView(button,p);
    }
    void reset(){body.removeAllViews();scroll.scrollTo(0,0);}
    void manage(boolean forget){
        reset();confirming=forget;
        if(forget){
            note("Forget your "+name+" login?",m.white);
            note("You’ll need to enter it again. Your other logins, favorites and contacts will stay on this device.",m.muted);
            action("Keep login",m.mint,()->manage(false));
            action("Yes, forget login",0xffffad98,()->{
                if(m.master!=null||m.busy||m.form!=this)return;
                try{login.forget();dismiss();m.message(name+" login removed");}
                catch(Exception e){m.journal.toast("Could not remove saved login");}
            });
        }else{
            Login.Profile info=login.profile();
            String saved=info==null?"":info.call;
            if(saved.isEmpty())note("Conduit cannot read this login. Replace it to reconnect.",0xffffc183);
            else if(!LoginInput.sameStation(saved,m.station())){
                note("Saved for "+saved+"  ·  Current station "+m.station(),0xffffc183);
                note("Switch back to "+saved+" in Settings or replace this login for "+m.station()+".",m.white);
            }else note("Login saved for "+saved,m.mint);
            if(info!=null){
                note("DMR ID  ·  "+info.id+(homebrew?"   /   Suffix  "+info.suffix:""),m.white);
                note("Master  ·  "+info.endpoint+(homebrew&&(info.endpoint.endsWith("]")||info.endpoint.indexOf(':')<0)?":62031":""),m.white);
            }
            note(homebrew?"Saving a new key replaces this login immediately. Conduit checks the key when you connect.":
                "Conduit keeps this login until a new connection succeeds with saving turned on.",m.white);
            action("Replace login",m.mint,this::edit);
            action("Forget login…",0xffffc183,()->manage(true));
        }
    }
    AudioRecovery pending;
    boolean checking;
    void refreshRecovery(){
        if(pending!=null&&isShowing()&&(pending!=m.recovery()||
                pending==AudioRecovery.WAIT&&m.link!=null&&checking!=m.link.checking))showRecovery();
    }
    void showRecovery(){
        reset();pending=m.recovery();
        note("BrandMeister setup",m.mint);
        if(pending==AudioRecovery.WAIT){
            checking=m.link.checking;
            if(checking){
                note("Checking handset…",m.white);
                note("Bluetooth connected. Waiting for the Motorola button controls.",m.muted);
                return;
            }
            note("Waiting for Kodiak",m.white);
            note("Turn the Motorola on. If it’s already on, turn it off and back on. Keep this screen open.",m.muted);
            action("Kodiak setup guide",m.mint,()->{dismiss();RadioPages.open(m,RadioPages.KODIAK);});
            return;
        }
        String label=pending.label;
        switch(pending){
            case ISSUE:note(m.handsetIssue.detail,m.white);label=m.handsetAction();break;
            case READY:note("Ready for login. You’re still offline.",m.white);break;
            case MIC:note("Allow microphone access to continue setup.",m.white);
                if(m.micBlocked())label="Open app settings";break;
            case PHONE:note("Start this device’s speaker and microphone before connecting.",m.white);break;
            case COMPANION:note("Resume silent companion mode. PTT stays locked.",m.white);break;
            default:note("Start the Motorola connection. The phone speaker stays off.",m.white);
        }
        AudioRecovery shown=pending;
        action(label,m.mint,()->{
            if(m.form!=this||!isShowing())return;
            if(shown!=m.recovery()){showRecovery();return;}
            if(shown==AudioRecovery.READY){edit();return;}
            if(shown==AudioRecovery.MIC||shown==AudioRecovery.ISSUE)dismiss();
            m.resumeAudio();
            refreshRecovery();
        });
    }
    boolean edit(){
        if(m.station().isEmpty()){dismiss();m.identity();return false;}
        if(!homebrew&&m.recovery()!=AudioRecovery.READY){showRecovery();return true;}
        pending=null;
        reset();
        note("Station  ·  "+m.station(),m.white);
        boolean locked=m.listenOnly()||m.journal.companion();
        note(m.journal.companion()?"Silent companion  ·  PTT locked":
            locked?"Listen only  ·  PTT locked":"PTT goes live on connection",locked?m.mint:0xffffc183);
        Login.Profile profileInfo=login.profile();
        boolean same=profileInfo!=null&&LoginInput.sameStation(profileInfo.call,m.station());
        EditText id=m.loginField(body,"DMR ID","7 digits",2);
        EditText server=m.loginField(body,homebrew?"Two-digit suffix":"Trusted master",homebrew?"00–99":"Hostname",homebrew?2:1|524288);
        if(same){
            id.setText(profileInfo.id);
            if(homebrew)server.setText(profileInfo.suffix);
        }else id.setText(Login.suggestedDmr(m,m.station()));
        EditText master=profile.custom()?m.loginField(body,"Trusted "+name+" master","Hostname or [IPv6], optional :port",1|524288):null;
        if(master!=null){
            master.setText(profileInfo!=null?profileInfo.endpoint:profile.defaultHost);
            note("Check the server with your network operator before saving. Default UDP port 62031.",m.muted);
        }
        int target=m.groups.dmr();
        boolean direct=Destination.direct(target);
        EditText group=homebrew?null:m.loginField(body,direct?"Direct contact":"Talkgroup","Number",2);
        if(!homebrew){
            server.setText(profileInfo!=null?profileInfo.endpoint:"3102.master.brandmeister.network");
            BrandMeisterMaster.attach(m,body,server);
            group.setText(Integer.toString(Destination.number(target)));group.setEnabled(!direct);
        }
        key=m.loginField(body,homebrew?name+" network key":"Hotspot security password",homebrew?name+" key":"Password",129);
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        key.setSaveEnabled(false);
        key.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        CheckBox show=check(homebrew?"Show key":"Show password",false);
        show.setOnCheckedChangeListener((button,on)->{
            key.setTransformationMethod(on?null:android.text.method.PasswordTransformationMethod.getInstance());
            key.setSelection(key.length());
        });
        CheckBox remember=homebrew?null:check("Save encrypted login on this device",true);
        if(profile.custom())note("Use a unique suffix and this network’s own key. PTT uses slot 2.",m.muted);
        else if(homebrew)note("Use a unique suffix. PTT uses slot 2. For listening, set a static group for this endpoint in TGIF Self-Care.",m.muted);
        action(homebrew?"Save login":"Connect",m.mint,()->{
            if(!m.foreground||m.busy||m.master!=null||m.form!=this)return;
            if(!homebrew&&m.recovery()!=AudioRecovery.READY){key.getText().clear();showRecovery();return;}
            String number=id.getText().toString(),host=server.getText().toString().trim();
            String endpoint=master==null?Tgif.HOST:master.getText().toString().trim();
            if(master!=null&&!LoginInput.endpoint(endpoint)){error(master,"Use a hostname or [IPv6] and an optional port from 1 to 65535");return;}
            if(!LoginInput.id(number)){error(id,"Use a seven-digit DMR ID");return;}
            if(homebrew&&!LoginInput.suffix(host)){error(server,"Use two digits");return;}
            if(!homebrew&&!LoginInput.host(host)){error(server,"Enter only a hostname or IPv4 address");return;}
            if(!homebrew&&!direct&&!LoginInput.group(group.getText().toString())){error(group,"Enter a talkgroup from 1 to 16777215");return;}
            if(!homebrew&&Destination.self(target,Integer.parseInt(number))){error(id,Destination.OWN_ID);return;}
            if(key.length()==0){error(key,homebrew?"Enter your "+name+" key":"Enter your hotspot password");return;}
            byte[] secret=key.getText().toString().getBytes(StandardCharsets.UTF_8);
            try{
                if(homebrew){
                    if(!login.save(login.seal(m.station(),Integer.parseInt(number+host),endpoint,secret)))throw new Exception();
                    m.message(name+" login saved • select a group and connect");
                }else m.join(m.station(),Integer.parseInt(number),host,direct?target:Integer.parseInt(group.getText().toString()),secret,remember.isChecked());
                dismiss();
            }catch(IllegalArgumentException e){m.journal.toast(homebrew?"Cannot save encrypted "+name+" login":e.getMessage());}
            catch(Exception e){m.journal.toast("Could not save login");}
            finally{Arrays.fill(secret,(byte)0);}
        });
        return true;
    }
    CheckBox check(String title,boolean checked){
        CheckBox box=new CheckBox(m);box.setText(title);box.setTextColor(m.white);box.setTextSize(16);
        box.setMinHeight(d(50));box.setChecked(checked);body.addView(box);return box;
    }
    void error(EditText field,String message){field.requestFocus();field.setError(message);}
}
