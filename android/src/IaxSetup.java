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

/** The operator's address and credentials are one authenticated, station-bound record. */
final class IaxSetup {
    static final String ALIAS="relay.iax.direct.v1";
    static String key(String call,int n){return call+"."+n;}
    static SharedPreferences prefs(android.content.Context m){return m.getSharedPreferences("iaxDirect",0);}
    static String record(Main m,int n){return prefs(m).getString(key(m.station(),n),"");}
    static String seal(String call,IaxNode node,byte[] secret)throws Exception{
        if(secret.length==0||secret.length>255)throw new IllegalArgumentException("Enter a password up to 255 bytes");
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE,Login.loadKey(ALIAS,true));
        if(c.getIV().length!=12)throw new IOException();
        c.updateAAD(key(call,node.destination).getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        bytes.write(c.getIV());
        DataOutputStream fields=new DataOutputStream(bytes);
        fields.writeUTF(node.endpoint());fields.writeUTF(node.user);
        fields.writeUTF(node.extension);fields.writeUTF(node.context);
        byte[] header=bytes.toByteArray();
        bytes.reset();bytes.write(c.getIV());
        byte[] encrypted=c.update(header,12,header.length-12);
        if(encrypted!=null)bytes.write(encrypted);
        bytes.write(c.doFinal(secret));
        return Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP);
    }
    static void connect(Main m,int n)throws Exception{
        String call=m.station(),sealed=record(m,n);
        open(call,n,sealed,(node,secret)->m.join(call,0,node.host,n,secret,false,false,Destination.target(n),sealed,node));
    }
    interface Opened {void accept(IaxNode node,byte[] secret);}
    static void open(String call,int n,String sealed,Opened opened)throws Exception{
        byte[] data=Base64.decode(sealed,Base64.NO_WRAP);
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE,Login.loadKey(ALIAS,false),new GCMParameterSpec(128,data,0,12));
        c.updateAAD(key(call,n).getBytes(StandardCharsets.UTF_8));
        byte[] plain=c.doFinal(data,12,data.length-12),secret=null;
        try{
            DataInputStream fields=new DataInputStream(new ByteArrayInputStream(plain));
            IaxNode node=new IaxNode(n,fields.readUTF(),fields.readUTF(),fields.readUTF(),fields.readUTF());
            secret=new byte[fields.available()];fields.readFully(secret);
            opened.accept(node,secret);
        }finally{
            Arrays.fill(plain,(byte)0);
            if(secret!=null)Arrays.fill(secret,(byte)0);
        }
    }
    static void show(Main m,int initial,Runnable saved){
        if(m.master!=null||m.form!=null||m.held||m.switching)return;
        String call=m.station();
        if(call.isEmpty()){m.journal.toast("Set your call sign first");return;}
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        m.form=dialog;dialog.setOnDismissListener(d->{if(m.form==dialog)m.form=null;});
        ScrollView scroll=new ScrollView(m);
        LinearLayout panel=m.box(false);
        int pad=m.dp(18);panel.setPadding(pad,pad,pad,pad);
        panel.setBackground(m.shape(m.card,22));scroll.addView(panel);
        TextView heading=m.label("IAX Direct",22,m.white);
        heading.setAccessibilityHeading(true);panel.addView(heading);
        TextView info=m.label("Use details from the node operator for "+call+". Conduit saves this login encrypted on this device. The network audio is unencrypted.",16,m.muted);
        info.setGravity(Gravity.START);info.setPadding(0,pad,0,0);panel.addView(info);
        int text=InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        EditText number=m.loginField(panel,"Node number","12345",InputType.TYPE_CLASS_NUMBER);
        EditText endpoint=m.loginField(panel,"Server · host or [IPv6], optional port","node.example.org:4569",text);
        EditText user=m.loginField(panel,"Username","Operator-issued username",text);
        EditText password=m.loginField(panel,"Password","Node password",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText extension=m.loginField(panel,"Extension","Defaults to node number",text);
        EditText context=m.loginField(panel,"Context","Optional",text);
        Button save=m.button("Save node",m.mint,m.base);
        Button forget=m.button("Forget login",m.card,m.white);
        Runnable refresh=()->{
            boolean exists=false;
            try{exists=!record(m,Destination.iaxCode(number.getText().toString())).isEmpty();}catch(IllegalArgumentException ignored){}
            save.setText(exists?"Replace login":"Save node");
            forget.setVisibility(exists?View.VISIBLE:View.GONE);
        };
        number.addTextChangedListener(new android.text.TextWatcher(){
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(android.text.Editable s){refresh.run();}
        });
        if(Destination.iax(initial))number.setText(Destination.target(initial).substring(4));
        refresh.run();
        save.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching){dialog.dismiss();return;}
            byte[] secret=password.getText().toString().getBytes(StandardCharsets.UTF_8);
            try{
                String id=number.getText().toString().trim(),ext=extension.getText().toString().trim();
                int n=Destination.iaxCode(id);
                IaxNode node=new IaxNode(n,endpoint.getText().toString().trim(),user.getText().toString().trim(),
                    ext.isEmpty()?id:ext,context.getText().toString().trim());
                if(!prefs(m).edit().putString(key(call,n),seal(call,node,secret)).commit())throw new IOException();
                password.setText("");dialog.dismiss();saved.run();
                m.journal.toast("Saved • Direct Tune → "+Destination.target(n));
            }catch(IllegalArgumentException e){m.journal.toast(e.getMessage());}
            catch(Exception e){m.journal.toast("Could not save encrypted IAX login");}
            finally{Arrays.fill(secret,(byte)0);}
        });
        forget.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching)return;
            int n=Destination.iaxCode(number.getText().toString());
            prefs(m).edit().remove(key(call,n)).apply();dialog.dismiss();m.journal.toast("Login removed");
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
