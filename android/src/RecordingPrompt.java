package local.relay.voice;

import android.app.Dialog;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;

/** Scrollable confirmations with explicit, full-width actions. */
final class RecordingPrompt extends Dialog {
    final Main m;
    final LinearLayout body;
    RecordingPrompt(Main ui,String title){
        super(ui,android.R.style.Theme_Material_Dialog_NoActionBar);
        m=ui;setTitle(title);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        ScrollView scroll=new ScrollView(m);scroll.setBackground(m.shape(m.card,20));
        body=m.box(false);body.setGravity(Gravity.START);
        int p=m.dp(18);body.setPadding(p,p,p,p);scroll.addView(body);setContentView(scroll);
        TextView heading=m.label(title,22,m.white);heading.setGravity(Gravity.START);
        heading.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);heading.setAccessibilityHeading(true);
        body.addView(heading,-1,-2);
    }
    void note(String text,int color){
        TextView t=m.label(text,16,color);t.setGravity(Gravity.START);t.setPadding(0,m.dp(10),0,m.dp(4));
        body.addView(t,-1,-2);
    }
    void action(String text,int bg,int fg,Runnable run){
        Button b=m.button(text,bg,fg);b.setTextSize(16);b.setMinHeight(m.dp(52));
        int p=m.dp(10);b.setPadding(p,p,p,p);b.setOnClickListener(v->{dismiss();if(run!=null)run.run();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=p;body.addView(b,lp);
    }
    void open(){
        show();
        getWindow().setLayout(Math.min(m.dp(420),m.getResources().getDisplayMetrics().widthPixels-m.dp(28)),-2);
    }
    static void enable(SettingsPage page){
        Main m=page.m;
        RecordingPrompt p=new RecordingPrompt(m,"Record both sides of calls?");
        p.note("Only record when you have permission. Conduit saves incoming and outgoing audio separately on this device.",m.white);
        boolean transcribe=page.j.prefs.getBoolean("transcribe",false)&&page.j.whisper.ready();
        if(transcribe)p.note("Automatic transcription is on. Whisper will also save text for new recordings.",0xffffc183);
        p.note("Turning recording off later keeps existing recordings.",m.muted);
        p.action("Enable recording",m.mint,m.base,()->{
            if(!page.isShowing()||page.j.companion())return;
            page.toggle("record",true);
        });
        p.action("Cancel",0xff203747,m.white,null);p.open();
    }
    static void remove(Library l,JSONObject o){
        Journal j=l.j;Main m=l.m;
        String id=o.optString("id");
        ClipRemoval clip=new ClipRemoval(j.folder,id,o.toString(),!RecordingTools.text(o).isEmpty());
        String problem=clip.problem(j.clips.getString(id,null),j.pinned(id),Journal.processing.contains(id),j.playingId,false);
        if(!problem.isEmpty()){j.toast(problem);return;}
        String title=clip.present?"Delete recording?":clip.hasText?"Delete transcript?":"Remove entry?";
        RecordingPrompt p=new RecordingPrompt(m,title);
        p.note(j.title(o),m.white);
        if(clip.present)p.note("Audio on this device  ·  "+RecordingIndex.capacity(clip.bytes),m.mint);
        if(clip.canKeepText())p.note("Deleting only the audio keeps the transcript and your edits searchable. You won’t be able to play or transcribe this clip again.",m.white);
        if(!clip.present&&clip.hasText)p.note("This entry has no audio file. Deleting the text also removes your edits.",m.white);
        p.note("Deletion is permanent. Your logbook contacts stay saved.",m.muted);
        p.action("Cancel",m.mint,m.base,null);
        if(clip.canKeepText())p.action("Delete audio, keep text",0xff203747,m.white,()->apply(l,clip,true));
        String label=clip.present?(clip.hasText?"Delete audio and text":"Delete audio"):(clip.hasText?"Delete transcript":"Remove entry");
        p.action(label,0xff203747,0xffffac9a,()->apply(l,clip,false));p.open();
    }
    static void apply(Library l,ClipRemoval clip,boolean keepText){
        if(!l.isShowing())return;
        Journal j=l.j;String id=clip.id;
        String error=clip.problem(j.clips.getString(id,null),j.pinned(id),Journal.processing.contains(id),j.playingId,keepText);
        if(!error.isEmpty()){j.toast(error);l.render();return;}
        JSONObject kept=null;
        if(keepText){
            try{kept=new JSONObject(clip.record).put("audioRemoved",true);}
            catch(Exception e){j.toast("Could not preserve transcript. Audio kept.");return;}
        }
        if(clip.present&&!clip.file.delete()){j.toast("Could not delete the audio file.");return;}
        l.expanded="";
        if(keepText){
            j.put(j.clips,kept);j.toast("Audio deleted. Transcript kept.");
        }else{
            j.clips.edit().remove(id).apply();j.pins.edit().remove(id).apply();
            j.toast(clip.present?"Recording deleted":clip.hasText?"Transcript deleted":"Entry removed");
        }
    }
}
