package local.relay.voice;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.view.*;
import android.widget.*;

final class RadioNoticePage {
    private static final String LICENSE="amateurLicenseConfirmed";
    static boolean confirmed(Context context){
        return context.getSharedPreferences("setup",0).getBoolean(LICENSE,false);
    }
    static void references(Main m,LinearLayout parent){
        for(int i=0;i<RadioNotice.REFERENCES.length;i++){
            String url=RadioNotice.URLS[i];
            Button link=m.button(RadioNotice.REFERENCES[i]+"  ↗",m.card,0xff98d7ff);
            link.setContentDescription(RadioNotice.REFERENCES[i]+". Open in browser");
            link.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            link.setPadding(m.dp(12),m.dp(10),m.dp(12),m.dp(10));link.setMinimumHeight(m.dp(50));
            link.setOnClickListener(v->{
                try{m.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}
                catch(android.content.ActivityNotFoundException|SecurityException e){Toast.makeText(m,"No browser available",Toast.LENGTH_SHORT).show();}
            });
            LinearLayout.LayoutParams row=new LinearLayout.LayoutParams(-1,-2);
            row.bottomMargin=m.dp(7);parent.addView(link,row);
        }
    }
    private static void paragraph(Main m,LinearLayout parent,String s,int size,int color,boolean bold){
        TextView text=m.label(s,size,color);text.setGravity(Gravity.START);text.setLineSpacing(m.dp(2),1);
        if(bold)text.setTypeface(Typeface.DEFAULT_BOLD);
        if(size>20)text.setAccessibilityHeading(true);
        text.setPadding(0,0,0,m.dp(15));parent.addView(text,-1,-2);
    }
    static void show(Main m){
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);
        root.setPadding(m.dp(18),m.dp(12),m.dp(18),m.dp(12));ScreenInsets.apply(root);
        ScrollView scroll=new ScrollView(m);LinearLayout body=m.box(false);
        scroll.addView(body);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        paragraph(m,body,RadioNotice.TITLE,24,m.white,true);
        paragraph(m,body,RadioNotice.LINKED,17,m.white,false);
        paragraph(m,body,RadioNotice.WARNING,17,0xffffc183,true);
        paragraph(m,body,RadioNotice.RULE,16,m.white,false);
        paragraph(m,body,"47 U.S.C. § 301 · 47 CFR §§ 97.5(a), 97.7",15,m.muted,true);
        CheckBox confirm=new CheckBox(m);
        confirm.setText(RadioNotice.CONFIRM);confirm.setTextColor(m.white);confirm.setTextSize(17);
        confirm.setButtonTintList(android.content.res.ColorStateList.valueOf(m.mint));
        confirm.setPadding(m.dp(9),m.dp(9),0,m.dp(9));confirm.setMinHeight(m.dp(54));
        confirm.setSaveEnabled(false);confirm.setChecked(false);
        body.addView(confirm,-1,-2);
        Button done=m.button("Continue",m.mint,m.base);
        done.setTypeface(Typeface.DEFAULT_BOLD);done.setMinimumHeight(m.dp(54));done.setPadding(m.dp(8),m.dp(10),m.dp(8),m.dp(10));
        done.setEnabled(false);done.setAlpha(.48f);
        confirm.setOnCheckedChangeListener((v,checked)->{done.setEnabled(checked);done.setAlpha(checked?1f:.48f);});
        done.setOnClickListener(v->{
            if(!confirm.isChecked()||!done.isEnabled())return;
            done.setEnabled(false);
            m.getSharedPreferences("setup",0).edit().putBoolean(LICENSE,true).putInt(StartupGuide.STEP,0).apply();
            m.recreate();
        });
        body.addView(done,-1,-2);
        Button exit=m.button("Exit Conduit",m.base,m.muted);
        exit.setMinimumHeight(m.dp(52));exit.setOnClickListener(v->m.finish());body.addView(exit,-1,-2);
        paragraph(m,body,"Read the law and FCC rules",17,m.muted,true);
        references(m,body);
        m.setContentView(root);
    }
}
