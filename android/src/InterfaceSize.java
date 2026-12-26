package local.relay.voice;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;

/** Scale only Conduit's views, without changing system display or text preferences. */
enum InterfaceSize {
    COMPACT("Compact",100), LARGE("Large",112), EXTRA("Extra large",125);
    final String label;
    final int percent;
    InterfaceSize(String label,int percent){this.label=label;this.percent=percent;}
    static InterfaceSize read(Context base){
        int value=base.getSharedPreferences("appearance",0).getInt("size",100);
        for(InterfaceSize size:values())if(value==size.percent)return size;
        return COMPACT;
    }
    Resources scaled(Context base){
        if(this==COMPACT)return null;
        Configuration system=base.getResources().getConfiguration();
        if(system.densityDpi<=0)return null;
        // Preserve enough logical width for the four tabs. Allocate the
        // remaining enlargement to type when the display is already narrow.
        float factor=percent/100f;
        float density=Math.min(factor,Math.max(1,system.screenWidthDp/312f));
        Configuration delta=new Configuration();
        delta.densityDpi=Math.round(system.densityDpi*density);
        delta.screenWidthDp=Math.round(system.screenWidthDp/density);
        delta.screenHeightDp=Math.round(system.screenHeightDp/density);
        delta.smallestScreenWidthDp=Math.round(system.smallestScreenWidthDp/density);
        if(factor>density)delta.fontScale=system.fontScale*factor/density;
        return base.createConfigurationContext(delta).getResources();
    }
}
