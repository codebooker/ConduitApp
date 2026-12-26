package local.relay.voice;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.graphics.Insets;

/** Android 15 draws full-screen activity and dialog content behind system bars. */
final class ScreenInsets {
    static void apply(View root){
        if(Build.VERSION.SDK_INT<35)return;
        int left=root.getPaddingLeft(),top=root.getPaddingTop(),right=root.getPaddingRight(),bottom=root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v,window)->{
            Insets safe=window.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            v.setPadding(left+safe.left,top+safe.top,right+safe.right,bottom+safe.bottom);
            return window;
        });
    }
}
