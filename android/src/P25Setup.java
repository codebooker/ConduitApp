package local.relay.voice;

import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;

/** Device-local station metadata, kept separate from every network password. */
final class P25Setup {
    static void show(Main m,Runnable saved){show(m,saved,false);}
    static void show(Main m,Runnable saved,boolean nx){
        if(m.master!=null||m.form!=null||m.held||m.switching)return;
        String call=m.station();
        if(call.isEmpty()){m.journal.toast("Set your call sign first");return;}
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        m.form=dialog;dialog.setOnDismissListener(d->{if(m.form==dialog)m.form=null;});
        ScrollView scroll=new ScrollView(m);
        LinearLayout panel=m.box(false);
        int pad=m.dp(18);panel.setPadding(pad,pad,pad,pad);
        panel.setBackground(m.shape(m.card,22));scroll.addView(panel);
        TextView heading=m.label(nx?"NXDN radio ID":"DMR & P25 radio ID",22,m.white);
        heading.setAccessibilityHeading(true);panel.addView(heading);
        TextView info=m.label(nx?"Enter the separate NXDN ID assigned to "+call+". Leave blank to listen only. Do not shorten a DMR ID.":"Use your assigned ID for "+call+". P25 uses this ID. Seven-digit IDs also fill new DMR logins. Existing network logins stay unchanged. M17 uses your call sign.",16,m.muted);
        info.setGravity(Gravity.START);info.setPadding(0,pad,0,pad);panel.addView(info);
        EditText input=m.field(panel,"Radio ID",android.text.InputType.TYPE_CLASS_NUMBER);
        input.setId(View.generateViewId());heading.setLabelFor(input.getId());
        int current=nx?m.nxdnId():m.p25Id();
        if(current!=0)input.setText(Integer.toString(current));
        input.setSelectAllOnFocus(true);
        Button save=m.button("Save radio ID",m.mint,m.base);
        save.setOnClickListener(v->{
            String raw=input.getText().toString().trim();
            int id=nx?Nxdn.radioId(raw):P25.parseId(input.getText().toString().trim());
            if(id==0&&(!nx||!raw.isEmpty())){input.setError(nx?"Use an assigned ID from 1 to 65534":"Enter an assigned ID from 1 to 16777214");return;}
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching){dialog.dismiss();return;}
            m.getSharedPreferences("identity",0).edit().putString((nx?"nxdn.":"p25.")+call,id==0?"":Integer.toString(id)).apply();
            dialog.dismiss();saved.run();
        });
        Button cancel=m.button("Cancel",m.card,m.white);
        cancel.setOnClickListener(v->dialog.dismiss());
        m.add(panel,save,54);m.add(panel,cancel,50);
        dialog.setContentView(scroll);
        Window window=dialog.getWindow();window.setBackgroundDrawable(new ColorDrawable(0));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();window.setLayout(Math.min(m.dp(440),m.getResources().getDisplayMetrics().widthPixels-m.dp(24)),-2);
    }
}
