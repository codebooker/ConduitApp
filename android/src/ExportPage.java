package local.relay.voice;

import android.app.Dialog;
import android.view.*;
import android.widget.*;
import android.graphics.Typeface;
import java.util.*;
import org.json.JSONObject;

/** Prepare the exact bytes being previewed away from the UI and audio workers. */
final class ExportPage extends Dialog {
    final Journal journal;
    final Main m;
    final LinearLayout body;
    final ScrollView scroll;
    final Button back;
    final TextView title;
    final ListView entries;
    Runnable returnToSummary;
    int generation;
    boolean preview;
    static final String[] names={"Spreadsheet","Radio logbook","LoTW / TQSL"};
    final String query;
    final List<JSONObject> matches;
    boolean limited;
    ExportPage(Journal j){this(j,"",Collections.emptyList());}
    ExportPage(Journal j,String search,List<JSONObject> rows){
        super(j.ui,android.R.style.Theme_Material_NoActionBar);
        journal=j;m=j.ui;query=search;limited=!search.isEmpty();
        matches=new ArrayList<>();
        for(JSONObject row:rows)if(row.optBoolean("saved")||row.optBoolean("sent"))matches.add(row);
        Collections.reverse(matches);
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);ScreenInsets.apply(root);
        LinearLayout bar=m.box(true);bar.setPadding(d(12),d(8),d(12),d(8));root.addView(bar);
        back=button("Done",this::leave);bar.addView(back);
        title=text("Export logbook",21,m.white,true);title.setPadding(d(12),0,0,0);
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        scroll=new ScrollView(m);body=m.box(false);body.setPadding(d(16),d(6),d(16),d(30));
        scroll.addView(body);root.addView(scroll,-1,0);((LinearLayout.LayoutParams)scroll.getLayoutParams()).weight=1;
        entries=new ListView(m);entries.setVisibility(View.GONE);
        entries.setPadding(d(16),d(4),d(16),d(22));entries.setDivider(null);entries.setDividerHeight(d(9));
        root.addView(entries,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root);
    }
    int d(int n){return m.dp(n);}
    TextView text(String s,int size,int color,boolean bold){
        TextView t=m.label(s,size,color);t.setGravity(Gravity.START);t.setLineSpacing(d(2),1);
        if(bold)t.setTypeface(Typeface.DEFAULT_BOLD);return t;
    }
    void add(View v){LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.bottomMargin=d(12);body.addView(v,lp);}
    Button button(String title,Runnable fn){
        Button b=m.button(title,m.card,m.mint);b.setMinHeight(d(50));b.setMinimumHeight(d(50));b.setPadding(d(12),d(8),d(12),d(8));
        b.setOnClickListener(v->fn.run());return b;
    }
    void open(){choose();show();}
    @Override public void onBackPressed(){leave();}
    void leave(){
        if(returnToSummary!=null)returnToSummary.run();
        else if(preview)choose();else dismiss();
    }
    void clear(boolean review){
        title.setText("Export logbook");
        returnToSummary=null;entries.setAdapter(null);entries.setVisibility(View.GONE);scroll.setVisibility(View.VISIBLE);
        generation++;preview=review;body.removeAllViews();scroll.scrollTo(0,0);back.setText(review?"‹ Back":"Done");
    }
    RadioButton option(String title,boolean selected){
        RadioButton b=new RadioButton(m);b.setId(View.generateViewId());
        b.setText(title);b.setTextColor(m.white);b.setTextSize(16);b.setMinHeight(d(50));
        b.setButtonTintList(android.content.res.ColorStateList.valueOf(m.mint));b.setChecked(selected);
        b.setPadding(d(8),d(6),0,d(6));return b;
    }
    String scope(){return limited?"Search results  ·  “"+query+"”":"All saved contacts";}
    void choose(){
        clear(false);
        if(query.isEmpty())add(text("All saved contacts. Drafts stay on this device.",16,m.muted,false));
        else{
            add(text("Search  ·  “"+query+"”",17,m.white,true));
            RadioGroup group=new RadioGroup(m);group.setOrientation(LinearLayout.VERTICAL);
            group.setBackground(m.shape(m.card,18));group.setPadding(d(10),d(2),d(10),d(2));
            RadioButton filtered=option("Search results  ·  "+matches.size()+" saved",limited);
            RadioButton all=option("All saved contacts",!limited);
            group.addView(filtered,-1,-2);group.addView(all,-1,-2);
            group.setOnCheckedChangeListener((g,id)->{
                if(id!=filtered.getId()&&id!=all.getId())return;
                boolean next=id==filtered.getId();
                if(next!=limited){limited=next;choose();}
            });
            add(group);
            if(limited&&matches.isEmpty()){
                add(text("No saved contacts match. Change your search or select all saved contacts.",16,m.white,false));
                return;
            }
            add(text("Drafts stay on this device.",15,m.muted,false));
        }
        String[] formats={"CSV","ADIF","ADIF"};
        String[] notes={"For Google Sheets or Excel. Includes QRZ status and contacts without a band.",
            "For compatible logging apps. Includes contacts without a band.",
            "Only contacts with a band. Review eligibility and sign separately in TQSL."};
        for(int i=0;i<names.length;i++){
            int type=i;
            LinearLayout card=m.box(false);card.setPadding(d(16),d(14),d(16),d(14));card.setBackground(m.shape(m.card,18));
            String heading=names[i]+"  ·  "+formats[i];
            TextView h=text(heading,18,m.mint,true);h.setPadding(0,0,0,d(6));card.addView(h,-1,-2);
            card.addView(text(notes[i],16,m.white,false),-1,-2);
            int shown=generation;
            card.setFocusable(true);card.setContentDescription(heading+". "+notes[i]);card.setOnClickListener(v->{if(generation==shown&&isShowing())prepare(type);});add(card);
        }
    }
    boolean active(int version){
        return version==generation&&isShowing()&&!m.isDestroyed()&&!m.isFinishing();
    }
    boolean matchesCurrent(){
        Map<String,?> current=journal.contacts.getAll();
        Set<String> seen=new HashSet<>();
        for(JSONObject row:matches){
            String id=row.optString("id");
            if(!LogExport.unchanged(seen,id,row.toString(),current.get(id)))return false;
        }
        return !matches.isEmpty();
    }
    void prepare(int type){
        if(limited&&matches.isEmpty())return;
        clear(true);int version=generation;
        boolean filtered=limited;
        add(text("Preparing "+names[type]+"…",18,m.mint,true));
        journal.indexer.execute(()->{
            LogExport.Batch batch=new LogExport.Batch(type);
            List<JSONObject> records;
            if(filtered){
                records=matches;
                if(!matchesCurrent()){
                    m.runOnUiThread(()->{if(active(version))changed();});
                    return;
                }
            }else{
                records=journal.list(journal.contacts);Collections.reverse(records);
            }
            for(JSONObject o:records){
                if(Thread.currentThread().isInterrupted())return;
                boolean sent=o.optBoolean("sent");
                String status=LogExport.status(sent,o.optBoolean("qrzFound"),type==0&&QrzJob.queued(m,o),o.has("qrzIssue"));
                batch.add(sent||o.optBoolean("saved"),o.optString("mine"),o.optString("peer"),o.optString("target"),
                    o.optLong("time"),o.optString("band"),o.optBoolean("radio"),status);
            }
            byte[] data=batch.data();
            m.runOnUiThread(()->{if(active(version))review(batch,data);});
        });
    }
    void changed(){
        clear(true);
        add(text("Search results changed",22,m.white,true));
        add(text("Return to Contacts and review your matches before exporting again.",16,m.muted,false));
        add(button("Return to contacts",this::dismiss));
    }
    void inspect(LogExport.Batch b,byte[] data,boolean excluded,int version){
        if(!active(version))return;
        int y=scroll.getScrollY();
        generation++;scroll.setVisibility(View.GONE);entries.setVisibility(View.VISIBLE);
        returnToSummary=()->{
            review(b,data);
            scroll.post(()->scroll.scrollTo(0,y));
        };
        List<LogExport.Entry> items=excluded?b.skipped:b.exported;
        String heading=(excluded?"Skipped":"Included")+"  ·  "+items.size();
        title.setText(heading);
        int color=excluded?0xffffc183:m.mint;
        entries.setContentDescription(heading);
        entries.setAdapter(new BaseAdapter(){
            public int getCount(){return items.size();}
            public LogExport.Entry getItem(int i){return items.get(i);}
            public long getItemId(int i){return i;}
            public boolean areAllItemsEnabled(){return false;}
            public boolean isEnabled(int i){return false;}
            public View getView(int i,View old,ViewGroup parent){
                LinearLayout box=old instanceof LinearLayout?(LinearLayout)old:m.box(false);
                box.removeAllViews();box.setBackground(m.shape(m.card,16));box.setPadding(d(16),d(14),d(16),d(14));
                LogExport.Entry e=getItem(i);
                if(i==0)box.addView(text(names[b.type]+"  ·  "+scope(),15,color,true));
                box.addView(text(e.peer.isEmpty()?"Unknown contact":e.peer,20,m.white,true));
                box.addView(text((e.mine.isEmpty()?"Unknown station":e.mine)+"  ·  "+e.target,16,m.white,false));
                if(e.time>0)box.addView(text(Contact.utc(e.time,"MMM d, yyyy  HH:mm:ss")+" UTC",15,m.muted,false));
                box.addView(text((e.radio?"Radio companion":"Conduit internet")+"  ·  "+Bands.compact(e.band),15,m.muted,false));
                if(!e.note.isEmpty())box.addView(text((excluded?"Skipped  ·  ":"QRZ  ·  ")+e.note,15,color,true));
                return box;
            }
        });
        entries.setSelection(0);
    }
    void review(LogExport.Batch b,byte[] data){
        clear(true);int warn=0xffffc183;
        add(text(scope(),16,m.white,true));
        add(text(names[b.type]+(b.type==0?"  ·  .csv":"  ·  .adi"),17,m.muted,true));
        add(text(b.included+" contact"+(b.included==1?"":"s")+" included",24,m.mint,true));
        if(b.withoutBand>0)add(text(b.withoutBand+" included without a band",16,m.white,false));
        if(b.drafts>0)add(text("Drafts skipped  ·  "+b.drafts,16,m.white,false));
        if(b.missingBand>0)add(text("No radio band  ·  "+b.missingBand+" skipped",16,warn,false));
        if(b.invalid>0)add(text("Incomplete or invalid  ·  "+b.invalid+" skipped. Check call signs, dates and bands.",16,warn,false));
        int summaryVersion=generation;
        if(!b.exported.isEmpty())add(button("View included contacts",()->inspect(b,data,false,summaryVersion)));
        if(!b.skipped.isEmpty())add(button("View skipped contacts",()->inspect(b,data,true,summaryVersion)));
        if(b.type==LogExport.LOTW){
            if(b.client>0)add(text("Conduit internet contacts included  ·  "+b.client,16,warn,true));
            add(text("Verify each contact and the RF band you used before signing. A preset band alone does not establish eligibility.",16,m.white,false));
        }
        if(b.included>0){
            add(text("No audio, transcripts or passwords. Choose where Android saves the file.",15,m.muted,false));
            int reviewed=generation;
            Button save=button("Choose location",()->{
                if(!active(reviewed))return;
                if(!limited){dismiss();journal.saveExport(b.type,data);return;}
                clear(true);int version=generation;
                add(text("Checking selected contacts…",18,m.mint,true));
                journal.indexer.execute(()->{
                    boolean valid=matchesCurrent();
                    m.runOnUiThread(()->{
                        if(!active(version))return;
                        if(!valid){changed();return;}
                        dismiss();journal.saveExport(b.type,data);
                    });
                });
            });
            save.setBackground(m.shape(m.mint,15));save.setTextColor(m.base);add(save);
        }else add(text("Review your saved contacts or try another format.",16,m.white,false));
        add(button("Change format",this::choose));
    }
}
