package local.relay.voice;

import android.graphics.Typeface;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;

final class BandPicker extends Button {
    private final Main m;
    private String value;
    private final String title;
    BandPicker(Main m,String title,String initial,int color,Consumer<String> choose){
        super(m);this.m=m;this.title=title;
        setAllCaps(false);setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        setPadding(m.dp(15),m.dp(8),m.dp(12),m.dp(8));setMinHeight(m.dp(54));setTextSize(18);
        setTextColor(m.mint);setBackground(m.shape(color,13));select(initial);
        setOnClickListener(v->open(choose));
    }
    String value(){return value;}
    void select(String band){
        value=band;setText(Bands.label(value)+"    ▾");
        setContentDescription(title+", "+Bands.label(value)+", choose band");
    }
    void open(Consumer<String> choose){
        m.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(getWindowToken(),0);
        List<String> options=new ArrayList<>(Arrays.asList(Bands.OPTIONS));
        if(!options.contains(value))options.add(0,value);
        ListPopupWindow list=new ListPopupWindow(m);
        list.setAnchorView(this);list.setModal(true);list.setWidth(getWidth());
        list.setBackgroundDrawable(m.shape(0xff203747,14));
        list.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        list.setAdapter(new BaseAdapter(){
            public int getCount(){return options.size();}
            public String getItem(int i){return options.get(i);}
            public long getItemId(int i){return i;}
            public View getView(int i,View reuse,ViewGroup parent){
                String code=getItem(i);boolean checked=code.equals(value);
                TextView row=m.label((checked?"✓   ":"     ")+Bands.label(code),17,checked?m.mint:m.white);
                row.setSelected(checked);
                row.setTypeface(checked?Typeface.DEFAULT_BOLD:Typeface.DEFAULT);
                row.setContentDescription(Bands.label(code)+(checked?", selected":""));
                row.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);row.setMinHeight(m.dp(52));
                row.setPadding(m.dp(12),m.dp(8),m.dp(8),m.dp(8));return row;
            }
        });
        list.setOnItemClickListener((parent,v,i,id)->{
            String band=options.get(i);list.dismiss();select(band);choose.accept(band);
        });
        list.show();list.setSelection(0);
    }
}
