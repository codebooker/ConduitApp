package local.relay.voice;

import android.graphics.Typeface;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;

/** Small visual controls with full-height touch targets on the main tabs. */
final class CompactUi {
    static void tab(Main m,Button b,boolean selected){
        b.setSelected(selected);
        b.setTextColor(selected?m.mint:m.muted);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        LayerDrawable line=new LayerDrawable(new Drawable[]{new ColorDrawable(selected?m.mint:0xff293c4a)});
        line.setLayerHeight(0,m.dp(selected?2:1));
        line.setLayerGravity(0,Gravity.BOTTOM|Gravity.FILL_HORIZONTAL);
        b.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x224de5cc),line,
            new ColorDrawable(0xffffffff)));
    }
    // Keep short pairs on one line. Re-evaluate after font, width and locale changes.
    static LinearLayout pair(Main m,TextView name,TextView value){
        name.setIncludeFontPadding(false);value.setIncludeFontPadding(false);
        LinearLayout labels=new LinearLayout(m){
            @Override protected void onMeasure(int w,int h){
                boolean inline=MeasureSpec.getMode(w)!=MeasureSpec.UNSPECIFIED&&
                    name.getText().toString().indexOf('\n')<0&&value.getText().toString().indexOf('\n')<0&&
                    android.text.Layout.getDesiredWidth(name.getText(),name.getPaint())+
                    android.text.Layout.getDesiredWidth(value.getText(),value.getPaint())+m.dp(16)<=MeasureSpec.getSize(w);
                int direction=inline?HORIZONTAL:VERTICAL;
                if(getOrientation()!=direction){
                    setOrientation(direction);
                    LayoutParams a=(LayoutParams)name.getLayoutParams();
                    a.width=inline?0:-1;a.weight=inline?1:0;
                    value.setPaddingRelative(inline?m.dp(10):0,inline?0:m.dp(2),0,0);
                }
                super.onMeasure(w,h);
            }
        };
        labels.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(name,-1,-2);labels.addView(value,-2,-2);
        value.setPadding(0,m.dp(2),0,0);
        return labels;
    }
}
