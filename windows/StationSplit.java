package local.relay.voice;

import java.awt.Component;
import java.util.prefs.Preferences;
import javax.swing.JSplitPane;

// Keep the user's requested split separate from the position Swing can fit today.
class StationSplit extends JSplitPane {
    final boolean across;
    double fraction;
    int recentHeight,previousSpan;
    boolean fitting;
    StationSplit(int orientation,Component first,Component second,Preferences prefs){
        super(orientation,true,first,second);
        across=orientation==HORIZONTAL_SPLIT;
        fraction=prefs.getDouble("stationWidthFraction",.59);
        if(!(fraction>0&&fraction<1))fraction=.59;
        recentHeight=Math.max(130,prefs.getInt("recentHeight",174));
        addPropertyChangeListener(DIVIDER_LOCATION_PROPERTY,e->{
            if(fitting||previousSpan<=0||previousSpan!=span())return;
            int position=getDividerLocation();
            if(position<minimum(first)||position>previousSpan-minimum(second))return;
            if(across)fraction=(double)position/previousSpan;
            else recentHeight=previousSpan-position;
        });
    }
    int span(){
        int divider=getDividerSize();
        if(getUI() instanceof javax.swing.plaf.basic.BasicSplitPaneUI ui&&ui.getDivider()!=null){
            var size=ui.getDivider().getPreferredSize();
            divider=across?size.width:size.height;
        }
        return (across?getWidth():getHeight())-divider;
    }
    int minimum(Component c){var size=c.getMinimumSize();return across?size.width:size.height;}
    void savePosition(Preferences prefs){
        if(across)prefs.putDouble("stationWidthFraction",fraction);
        else prefs.putInt("recentHeight",recentHeight);
    }
    @Override public void doLayout(){
        fitting=true;
        try{
            int available=span();
            boolean resized=available>0&&previousSpan!=available;
            // Let Swing finish distributing the resize delta before restoring the
            // saved split. On Windows the initial maximize can precede first paint.
            super.doLayout();
            if(resized){
                previousSpan=available;
                int target=across?(int)Math.round(available*fraction):available-recentHeight;
                setDividerLocation(Math.max(minimum(getLeftComponent()),Math.min(target,available-minimum(getRightComponent()))));
                super.doLayout();
            }
        }finally{fitting=false;}
    }
}
