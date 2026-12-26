package local.relay.voice;

import android.view.*;
import android.widget.*;

/** View follows the process-wide transfer, including after activity recreation. */
final class ModelPanel {
    static void add(SettingsPage page){
        Whisper whisper=page.j.whisper;
        Main m=page.m;
        page.section("Whisper English");
        LinearLayout box=page.col();int pad=page.d(16);box.setPadding(pad,pad,pad,pad);
        page.group.addView(box,-1,-2);
        TextView status=page.text("",17,m.white,true);
        box.addView(status,-1,-2);
        if(Whisper.checking){
            status.setText("Verifying saved model…");
            status.postDelayed(new Runnable(){public void run(){
                if(!status.isAttachedToWindow()||!page.isShowing()||m.isDestroyed())return;
                if(Whisper.checking)status.postDelayed(this,250);
                else page.render();
            }},250);
            return;
        }
        ModelTransfer current=Whisper.active;
        if(current==null&&whisper.ready()){
            status.setText("Installed  ·  On this device");status.setTextColor(m.mint);
            page.note("Open Logbook → Recordings to transcribe a saved call. Turn on Transcribe calls for new recordings.");
            return;
        }
        ProgressBar progress=new ProgressBar(m,null,android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        if(current!=null)box.addView(progress,-1,page.d(26));
        Button action=m.button("",current==null?m.mint:0xff203747,current==null?m.base:m.white);
        action.setTextSize(17);action.setMinHeight(page.d(52));action.setPadding(pad,pad,pad,pad);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=page.d(12);box.addView(action,lp);
        if(current==null){
            String last=Whisper.last;
            status.setText(last.isEmpty()?"74 MiB  ·  English speech recognition":last);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            action.setText(last.isEmpty()?"Download Whisper English":"Retry download");
            action.setOnClickListener(v->{whisper.install();page.render();});
            page.note("Transcription runs on your device. Downloading the model leaves recording and transcription settings unchanged.");
            return;
        }
        action.setText("Cancel download");
        action.setOnClickListener(v->{Whisper.cancel(current);action.setEnabled(false);status.setText("Canceling…");});
        page.note("You can leave this screen. Return here to check progress.");
        status.post(new Runnable(){public void run(){
            if(!status.isAttachedToWindow()||!page.isShowing()||m.isDestroyed())return;
            if(current!=Whisper.active){page.render();return;}
            boolean waiting=current.bytes==0,canceled=current.canceled;
            progress.setIndeterminate(waiting&&!canceled);progress.setProgress(current.percent());
            status.setText(canceled?"Canceling…":waiting?"Connecting…":current.bytes==current.size?"Verifying model…":
                current.percent()+"%  ·  "+RecordingIndex.capacity(current.bytes)+" of "+RecordingIndex.capacity(current.size));
            action.setEnabled(!canceled);
            status.postDelayed(this,1400);
        }});
    }
}
