package local.relay.voice;

import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;
import android.content.SharedPreferences;
import android.text.InputType;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.io.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

final class EchoSetup {
    static final String ALIAS="relay.echolink.v1";
    static SharedPreferences prefs(android.content.Context m){return m.getSharedPreferences("echoLink",0);}
    static String record(Main m){return prefs(m).getString(m.station(),"");}
    static String seal(String call,EchoAccount account)throws Exception{
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,Login.loadKey(ALIAS,true));
        if(cipher.getIV().length!=12)throw new IOException();
        cipher.updateAAD(call.getBytes(StandardCharsets.UTF_8));
        byte[] plain=account.encode();
        try{
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            out.write(cipher.getIV());out.write(cipher.doFinal(plain));
            return Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP);
        }finally{Arrays.fill(plain,(byte)0);}
    }
    static byte[] open(String call,String sealed)throws Exception{
        byte[] data=Base64.decode(sealed,Base64.NO_WRAP);
        if(data.length<29)throw new IOException();
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,Login.loadKey(ALIAS,false),new GCMParameterSpec(128,data,0,12));
        cipher.updateAAD(call.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(data,12,data.length-12);
    }
    static void connect(Main m,int n)throws Exception{
        String call=m.station(),sealed=record(m);
        byte[] profile=open(call,sealed);
        try{m.join(call,0,"servers.echolink.org",n,profile,false,false,Destination.target(n),sealed);}
        finally{Arrays.fill(profile,(byte)0);}
    }
    static void show(Main m,Runnable saved){
        if(m.master!=null||m.form!=null||m.held||m.switching)return;
        String call=m.station();
        if(call.isEmpty()){m.journal.toast("Set your call sign first");return;}
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        m.form=dialog;dialog.setOnDismissListener(d->{if(m.form==dialog)m.form=null;});
        ScrollView scroll=new ScrollView(m);
        LinearLayout panel=m.box(false);
        int pad=m.dp(18);panel.setPadding(pad,pad,pad,pad);
        panel.setBackground(m.shape(m.card,22));scroll.addView(panel);
        TextView heading=m.label("EchoLink  ·  "+call,22,m.white);
        heading.setAccessibilityHeading(true);panel.addView(heading);
        TextView info=m.label("Use your validated EchoLink login. Conduit encrypts it on this device. The directory sends the password without encryption. Use a unique password.",16,m.muted);
        info.setGravity(Gravity.START);info.setPadding(0,pad,0,pad);panel.addView(info);
        int mask=InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD;
        EditText password=m.loginField(panel,"EchoLink password","Station password",mask);
        password.setSaveEnabled(false);
        RadioGroup modes=new RadioGroup(m);
        String[] labels={"Direct","Automatic","Proxy only"};
        for(int i=0;i<labels.length;i++){
            RadioButton choice=new RadioButton(m);choice.setId(View.generateViewId());
            choice.setText(labels[i]);choice.setTextSize(17);choice.setTextColor(m.white);
            choice.setButtonTintList(android.content.res.ColorStateList.valueOf(m.mint));
            choice.setMinHeight(m.dp(48));modes.addView(choice);
        }
        panel.addView(modes);
        TextView detail=m.label("",15,m.muted);detail.setGravity(Gravity.START);panel.addView(detail);
        LinearLayout proxy=m.box(false);panel.addView(proxy);
        EditText endpoint=m.loginField(proxy,"Trusted proxy","Host, host:port or [IPv6]:port",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText token=m.loginField(proxy,"Proxy password","Separate proxy password",mask);
        token.setSaveEnabled(false);
        CheckBox consent=new CheckBox(m);consent.setText("I trust this proxy with my EchoLink login");
        consent.setTextColor(m.white);consent.setTextSize(16);consent.setMinHeight(m.dp(52));proxy.addView(consent);
        modes.setOnCheckedChangeListener((group,id)->{
            int i=modes.indexOfChild(group.findViewById(id));
            proxy.setVisibility(i==0?View.GONE:View.VISIBLE);
            detail.setText(i==0?"Connect straight to the station. Your network must allow inbound UDP.":
                (i==1?"Try direct first. When reconnecting, Conduit can start with this proxy.":"Connect through this proxy.")+" The proxy can read your password.");
        });
        String sealed=record(m);
        int initial=0;
        if(!sealed.isEmpty()){
            try{
                byte[] raw=open(call,sealed);
                try(EchoAccount a=EchoAccount.decode(raw)){initial=a.mode.ordinal();endpoint.setText(a.endpoint);}
                finally{Arrays.fill(raw,(byte)0);}
            }catch(Exception bad){m.journal.toast("Replace this login to reconnect");}
        }
        modes.check(modes.getChildAt(initial).getId());
        Button save=m.button(sealed.isEmpty()?"Save login":"Replace login",m.mint,m.base);
        save.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching){dialog.dismiss();return;}
            EchoRoute.Mode mode=EchoRoute.Mode.values()[modes.indexOfChild(modes.findViewById(modes.getCheckedRadioButtonId()))];
            if(mode!=EchoRoute.Mode.DIRECT&&!consent.isChecked()){m.journal.toast("Confirm you trust this proxy");return;}
            byte[] secret=password.getText().toString().getBytes(StandardCharsets.UTF_8);
            byte[] other=token.getText().toString().getBytes(StandardCharsets.UTF_8);
            try(EchoAccount account=new EchoAccount(mode,endpoint.getText().toString(),secret,other)){
                if(!prefs(m).edit().putString(call,seal(call,account)).commit())throw new IOException();
                password.setText("");token.setText("");dialog.dismiss();saved.run();
                m.journal.toast("Saved • Direct Tune → EL and a node number");
            }catch(IllegalArgumentException e){m.journal.toast(e.getMessage());}
            catch(Exception e){m.journal.toast("Could not save encrypted EchoLink login");}
            finally{Arrays.fill(secret,(byte)0);Arrays.fill(other,(byte)0);}
        });
        Button forget=m.button("Forget login",m.card,m.white);
        forget.setVisibility(sealed.isEmpty()?View.GONE:View.VISIBLE);
        forget.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching)return;
            prefs(m).edit().remove(call).apply();dialog.dismiss();m.journal.toast("Login removed");
        });
        Button cancel=m.button("Cancel",m.card,m.white);cancel.setOnClickListener(v->dialog.dismiss());
        m.add(panel,save,54);m.add(panel,forget,50);m.add(panel,cancel,50);
        dialog.setContentView(scroll);
        Window window=dialog.getWindow();window.setBackgroundDrawable(new ColorDrawable(0));
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();window.setLayout(Math.min(m.dp(440),m.getResources().getDisplayMetrics().widthPixels-m.dp(24)),-2);
    }
}
