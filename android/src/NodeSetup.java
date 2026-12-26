package local.relay.voice;

import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;
import android.text.InputType;

final class NodeSetup {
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
        TextView heading=m.label("AllStarLink Node",22,m.white);
        heading.setAccessibilityHeading(true);panel.addView(heading);
        TextView info=m.label("Use a dedicated node assigned to "+call+". Connecting registers this device’s address with AllStarLink. Reusing an active node number can interrupt that node. Audio is unencrypted.",16,m.muted);
        info.setGravity(Gravity.START);info.setPadding(0,pad,0,0);panel.addView(info);
        String original=NodeRegistry.number(NodeRegistry.record(m,call));
        EditText number=m.loginField(panel,"Your assigned node","Local node number",InputType.TYPE_CLASS_NUMBER);
        number.setText(original);
        EditText password=m.loginField(panel,"Node password","From Node Settings",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        boolean exists=!original.isEmpty();
        CheckBox dedicated=new CheckBox(m);
        dedicated.setText("This node is reserved for Conduit");dedicated.setTextColor(m.white);dedicated.setMinHeight(m.dp(54));panel.addView(dedicated);
        Button save=m.button(exists?"Replace login":"Save login",m.mint,m.base);
        Button forget=m.button("Forget login",m.card,m.white);
        forget.setVisibility(exists?View.VISIBLE:View.GONE);
        save.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching){dialog.dismiss();return;}
            String id=number.getText().toString().trim();
            if(!id.matches("[1-9][0-9]{3,6}")){number.setError("Enter your assigned node number");return;}
            if(!dedicated.isChecked()){m.journal.toast("Confirm this node is reserved for Conduit");return;}
            String value=password.getText().toString();
            if(value.isEmpty()||value.length()>128){password.setError("Enter your node password");return;}
            try{
                NodeRegistry.save(m,call,id,value);
                password.setText("");dialog.dismiss();saved.run();
                m.journal.toast("Saved • Direct Tune → NODE and a destination number");
            }catch(Exception e){m.journal.toast("Could not save encrypted login");}
        });
        forget.setOnClickListener(v->{
            if(!call.equals(m.station())||m.master!=null||m.held||m.switching)return;
            NodeRegistry.prefs(m).edit().remove("node."+call).apply();dialog.dismiss();m.journal.toast("Login removed");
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
