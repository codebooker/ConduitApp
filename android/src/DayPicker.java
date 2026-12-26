package local.relay.voice;

import android.app.Dialog;
import android.view.*;
import android.widget.*;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

final class DayPicker extends Dialog {
    private static final DateTimeFormatter LABEL=DateTimeFormatter.ofPattern("EEE, MMM d, yyyy",Locale.US);

    DayPicker(Library l,String typed,ContactDate.Days days){
        this(l,typed,days,new ContactDate(typed)::marks,day->l.chooseDate(typed,day),false);
    }
    DayPicker(Library l,String typed,ContactDate.Days days,java.util.function.Predicate<LocalDate> marked,
              java.util.function.Consumer<LocalDate> choose,boolean clips){
        super(l.m,android.R.style.Theme_Material_NoActionBar);
        Main m=l.m;
        LinearLayout root=l.column();root.setBackgroundColor(m.base);
        root.setPadding(l.d(16),l.d(6),l.d(16),l.d(12));
        LinearLayout bar=l.line();
        TextView title=l.txt("UTC date",22,m.white,true);title.setAccessibilityHeading(true);
        l.fill(bar,title);bar.addView(l.btn("Cancel",this::dismiss));root.addView(bar,-1,-2);
        String label=clips?(l.onlyPins?"Pinned · ":"")+l.recordingFilter.label:l.stationPage()?l.station:l.reviewOnly?"WRL review":
            l.statusFilter==Archive.DRAFTS?"Drafts":l.statusFilter==Archive.SAVED?"Saved":"All contacts";
        String rest=clips?typed:ContactDate.withoutDate(typed);
        TextView context=l.txt(rest.isEmpty()?label:label+"  ·  "+rest,15,m.muted,false);
        context.setMaxLines(2);context.setEllipsize(android.text.TextUtils.TruncateAt.END);
        context.setPadding(0,l.d(10),0,l.d(12));root.addView(context,-1,-2);
        ListView list=new ListView(m);list.setDivider(null);list.setDividerHeight(l.d(8));
        List<LocalDate> dates=new ArrayList<>(days.counts.keySet());
        dates.add(0,null);
        list.setAdapter(new BaseAdapter(){
            public int getCount(){return dates.size();}
            public LocalDate getItem(int i){return dates.get(i);}
            public long getItemId(int i){return i;}
            public View getView(int i,View recycled,ViewGroup parent){
                LocalDate day=getItem(i);
                int count=day==null?days.total:days.counts.get(day);
                String name=day==null?"All dates":LABEL.format(day);
                boolean selected=marked.test(day);
                String number=count+(clips?" recording":" contact")+(count==1?"":"s");
                LinearLayout row=l.compact?l.column():l.line();
                row.setBackground(m.shape(selected?0xff164837:m.card,16));
                row.setPadding(l.d(14),l.d(12),l.d(14),l.d(12));row.setMinimumHeight(l.d(58));
                TextView date=l.txt((selected?"✓  ":"")+name,17,selected?m.mint:m.white,true);
                if(l.compact)row.addView(date,-1,-2);else l.fill(row,date);
                row.addView(l.txt(number,14,selected?m.mint:m.muted,false));
                row.setContentDescription(name+", "+number+(selected?", selected":""));
                return row;
            }
        });
        list.setOnItemClickListener((parent,v,i,id)->{
            if(!isShowing())return;
            dismiss();choose.accept(dates.get(i));
        });
        root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        ScreenInsets.apply(root);setContentView(root);
    }
}
