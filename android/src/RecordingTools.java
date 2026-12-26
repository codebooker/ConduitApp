package local.relay.voice;
import android.app.*;
import android.view.*;
import android.widget.*;
import android.text.InputType;
import org.json.JSONObject;
import java.util.*;

final class RecordingTools {
    static String text(JSONObject o){return RecordingIndex.text(o.optString("words"),o.optString("correction"));}
    static boolean available(Journal j,JSONObject o){
        return RecordingIndex.size(j.folder,o.optString("id"),o.optInt("rate"))>0;
    }
    static void storage(SettingsPage page){
        Journal j=page.j;Main m=page.m;
        page.section("Recording storage");
        TextView info=page.text("Checking this device…",16,m.white,false);
        int pad=page.d(16);info.setPadding(pad,pad,pad,pad);info.setLineSpacing(page.d(4),1);
        page.group.addView(info,-1,-2);
        if(j.indexer.isShutdown())return;
        j.indexer.execute(()->{
            RecordingIndex index=new RecordingIndex();
            for(Object value:j.clips.getAll().values()){
                try{
                    JSONObject clip=new JSONObject(value.toString());
                    String id=clip.optString("id");
                    index.add(j.folder,id,clip.optInt("rate"),j.pinned(id),clip.optString("words"),clip.optString("correction"),clip.optBoolean("audioRemoved"));
                }catch(Exception ignored){index.entries++;index.missing++;}
            }
            long free=j.folder.getUsableSpace(),model=j.whisper.model.length();
            String report=index.entries+(index.entries==1?" recording":" recordings")+"   ·   "+index.pinned+" pinned\n"+
                index.transcribed+" with text   ·   "+index.edited+" edited\n"+
                "Audio   "+RecordingIndex.capacity(index.bytes)+"  ·  "+index.duration()+"\n"+
                (j.whisper.ready()?"Whisper model   "+RecordingIndex.capacity(model):"Whisper model not installed")+"\n"+
                "Free on device   "+RecordingIndex.capacity(free);
            m.runOnUiThread(()->{
                if(!page.isShowing()||!info.isAttachedToWindow())return;
                info.setText(report);
                if(index.kept>0)info.append("\n"+index.kept+(index.kept==1?" transcript kept without audio":" transcripts kept without audio"));
                if(index.missing>0){
                    android.text.SpannableString warning=new android.text.SpannableString("\n"+index.missing+
                        (index.missing==1?" audio file unavailable":" audio files unavailable")+". Saved text is kept.");
                    warning.setSpan(new android.text.style.ForegroundColorSpan(0xffffc183),0,warning.length(),0);
                    info.append(warning);
                }
                if(free<RecordingIndex.RESERVE){info.setTextColor(0xffffc183);info.append("\nLow storage. New recordings will pause.");}
            });
        });
    }
    static void filters(Library l){
        Main m=l.m;
        Dialog dialog=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        LinearLayout box=l.column();int p=l.d(18);box.setPadding(p,p,p,p);dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        dialog.setTitle("Filter recordings");
        TextView heading=l.txt("Filter recordings",20,m.white,true);
        heading.setAccessibilityHeading(true);box.addView(heading);l.gap(box);
        if(l.onlyPins||l.recordingDay!=null||l.recordingFilter!=RecordingIndex.Filter.ALL||!l.query.isEmpty()){
            Button reset=l.btn("Clear filters and search",()->{dialog.dismiss();l.resetClipFilters();});
            reset.setTextColor(l.amber);
            box.addView(reset,-1,-2);l.gap(box);
        }
        Button date=l.btn(l.recordingDay==null?"Choose UTC date":"UTC date · "+l.recordingDay,()->{
            dialog.dismiss();l.pickRecordingDay();
        });
        date.setEnabled(l.clipIndex!=null);box.addView(date,-1,-2);
        l.gap(box);
        TextView section=l.txt("Recording type",15,m.muted,true);
        section.setAccessibilityHeading(true);box.addView(section);
        for(RecordingIndex.Filter f:RecordingIndex.Filter.values()){
            String label=f==RecordingIndex.Filter.ALL?"Any recording type":f.label;
            Button b=l.btn((l.recordingFilter==f?"✓  ":"")+label,()->{
                dialog.dismiss();l.recordingFilter=f;l.expanded="";l.render();l.listTop();
            });
            b.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);b.setSelected(l.recordingFilter==f);
            if(b.isSelected())b.setBackground(m.shape(0xff17493e,13));
            else {b.setBackgroundColor(m.card);b.setTextColor(m.white);}
            b.setPadding(l.d(10),l.d(8),l.d(10),l.d(8));
            box.addView(b,-1,-2);
        }
        box.addView(l.btn("Cancel",dialog::dismiss),-1,-2);
        ScrollView scroll=new ScrollView(m);scroll.setBackground(m.shape(m.card,22));scroll.setClipToOutline(true);scroll.addView(box);dialog.setContentView(scroll);dialog.show();
        dialog.getWindow().setLayout(Math.min(l.d(408),m.getResources().getDisplayMetrics().widthPixels-l.d(24)),-2);
    }
    static void confirmEdit(Library l,String title,String note,String action,boolean destructive,Runnable accept){
        Main m=l.m;
        Dialog prompt=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        prompt.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        LinearLayout body=l.column();int p=l.d(18);body.setPadding(p,p,p,p);
        body.setBackground(m.shape(m.card,20));
        body.addView(l.txt(title,21,m.white,true));
        TextView detail=l.txt(note,16,m.muted,false);detail.setPadding(0,l.d(10),0,p);body.addView(detail);
        Button keep=l.btn("Keep editing",prompt::dismiss);
        Button apply=l.btn(action,()->{prompt.dismiss();accept.run();});
        Button primary=destructive?keep:apply, secondary=destructive?apply:keep;
        primary.setBackground(m.shape(m.mint,14));primary.setTextColor(m.base);
        if(destructive)secondary.setTextColor(0xffffac9a);
        body.addView(primary,-1,-2);l.gap(body);body.addView(secondary,-1,-2);
        ScrollView scroll=new ScrollView(m);scroll.addView(body);
        prompt.setContentView(scroll);prompt.setTitle(title);prompt.show();
        prompt.getWindow().setLayout(Math.min(l.d(400),m.getResources().getDisplayMetrics().widthPixels-l.d(32)),-2);
    }
    static void edit(Library l,JSONObject o){
        Main m=l.m;Journal j=l.j;
        String id=o.optString("id"),original=o.optString("words"),saved=o.optString("correction");
        if(Journal.processing.contains(id)){j.toast("Wait for transcription to finish");return;}
        class Editor extends Dialog {
            Runnable confirm;
            Editor(){super(m,android.R.style.Theme_Material_NoActionBar);}
            @Override public void cancel(){if(confirm!=null)confirm.run();else super.cancel();}
        }
        Editor dialog=new Editor();
        LinearLayout root=l.column();root.setBackgroundColor(m.base);ScreenInsets.apply(root);
        LinearLayout bar=l.line();root.addView(bar);
        EditText field=new EditText(m);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);field.setSaveEnabled(false);
        field.setText(text(o));field.setTextSize(18);field.setTextColor(m.white);field.setHintTextColor(m.muted);
        field.setGravity(Gravity.TOP|Gravity.START);field.setHint("Type the transcript");field.setId(View.generateViewId());
        field.setBackground(m.shape(m.card,16));int p=l.d(16);field.setPadding(p,p,p,p);
        field.setMaxLines(Integer.MAX_VALUE);field.setVerticalScrollBarEnabled(true);
        Runnable cancel=()->{
            if(field.getText().toString().trim().equals(text(o))){dialog.dismiss();return;}
            confirmEdit(l,"Discard unsaved changes?","The saved transcript will stay as it was.","Discard changes",true,dialog::dismiss);
        };
        dialog.confirm=cancel;
        bar.setPadding(p,l.d(8),p,0);bar.addView(l.btn("Cancel",cancel));
        TextView who=l.txt(l.peer(o),18,m.white,true);who.setGravity(Gravity.CENTER);who.setMaxLines(1);m.fit(who,11,19);who.setLabelFor(field.getId());who.setContentDescription("Transcript for "+l.peer(o));l.fill(bar,who);
        Button save=l.btn("Save",()->{
            String value=field.getText().toString().trim();
            if(value.isEmpty()&&o.optBoolean("audioRemoved")){field.setError("Use Delete in Details to remove the transcript");return;}
            if(value.isEmpty()&&!original.isEmpty()){field.setError("Enter text or restore the original");return;}
            if(value.length()>32000){field.setError("Keep the transcript under 32,001 characters");return;}
            try{
                JSONObject latest=new JSONObject(j.clips.getString(id,""));
                if(!id.equals(latest.optString("id"))||Journal.processing.contains(id)||!original.equals(latest.optString("words"))||
                   !saved.equals(latest.optString("correction"))){j.toast("Recording changed. Reopen it before editing.");return;}
                if(value.equals(original.trim())||value.isEmpty())latest.remove("correction");
                else latest.put("correction",value);
                j.put(j.clips,latest);dialog.dismiss();j.toast("Transcript saved on this device");
            }catch(Exception e){j.toast("Recording is no longer available");}
        });
        save.setBackground(m.shape(m.mint,14));save.setTextColor(m.base);bar.addView(save);
        TextView caption=l.txt(o.optString("target")+"  ·  "+Contact.utc(o.optLong("time"),"MMM d  HH:mm")+" UTC",15,m.muted,false);
        caption.setPadding(p,p,p,p);root.addView(caption);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,0,1);lp.setMargins(p,0,p,p);root.addView(field,lp);
        Button restore=l.btn("Restore Whisper text",()->confirmEdit(l,"Restore Whisper text?",
            "This replaces your draft with the original transcript. Review it before saving.","Restore text",false,()->field.setText(original)));
        if(!original.isEmpty())root.addView(restore,-1,-2);
        // Measure actual usable space, including IME insets on edge-to-edge displays.
        // The header stays fixed. Closing the keyboard brings back the context and restore action.
        root.getViewTreeObserver().addOnGlobalLayoutListener(()->{
            int available=root.getHeight()-root.getPaddingTop()-root.getPaddingBottom();
            boolean compact=available<l.d(360);
            WindowInsets insets=root.getRootWindowInsets();
            boolean typing=android.os.Build.VERSION.SDK_INT>=30&&insets!=null
                ?insets.isVisible(WindowInsets.Type.ime())
                :available<l.d(m.getResources().getConfiguration().screenHeightDp-100);
            restore.setVisibility(compact&&typing?View.GONE:View.VISIBLE);
            int visibility=compact?View.GONE:View.VISIBLE;
            if(caption.getVisibility()!=visibility){
                caption.setVisibility(visibility);
                lp.topMargin=compact?l.d(8):0;lp.bottomMargin=compact?l.d(8):p;
                field.setLayoutParams(lp);
            }
        });
        dialog.setContentView(root);dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();
    }
}
