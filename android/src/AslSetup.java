package local.relay.voice;

import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;
import android.text.InputType;

final class AslSetup {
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
        TextView heading=m.label("AllStarLink",22,m.white);
        heading.setAccessibilityHeading(true);panel.addView(heading);
        TextView info=m.label("Portal account • "+call+"\n\nUse your validated AllStarLink account. ASL and WT both use AppAuth, the successor to WebTransceiver. Conduit stores the password encrypted on this device and sends it only to AllStarLink for a one-time token. Voice is unencrypted.",16,m.muted);
        info.setGravity(Gravity.START);info.setPadding(0,pad,0,0);panel.addView(info);
        EditText password=m.loginField(panel,"Portal password","Password for "+call,InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        boolean exists=!AslPortal.record(m,call).isEmpty();
        Button save=m.button(exists?"Replace login":"Save login",m.mint,m.base);
        Button forget=m.button("Forget login",m.card,m.white);
        forget.setVisibility(exists?View.VISIBLE:View.GONE);
        save.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching){dialog.dismiss();return;}
            String value=password.getText().toString();
            if(value.isEmpty()||value.codePointCount(0,value.length())>64){password.setError("Enter 1 to 64 characters");return;}
            try{
                AslPortal.save(m,call,value);
                password.setText("");dialog.dismiss();saved.run();
                m.journal.toast("Saved • Enter ASL and a node number in Direct Tune");
            }catch(Exception e){m.journal.toast("Could not save encrypted login");}
        });
        forget.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching)return;
            AslPortal.prefs(m).edit().remove("login."+call).apply();dialog.dismiss();m.journal.toast("Login removed");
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
