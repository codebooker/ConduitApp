package local.relay.voice;

import android.content.Context;
import android.os.SystemClock;
import android.view.View;

/** One cancellable UI tick per visible view. Never schedule radio work here. */
abstract class ScheduledView extends View {
    private boolean shown,focused;
    private long due;
    private final Runnable tick=()->{
        due=0;
        if(canAnimate())invalidate();
    };
    ScheduledView(Context context){super(context);}
    final boolean canAnimate(){return shown&&focused&&isAttachedToWindow();}
    final void cancelTick(){
        if(due!=0){removeCallbacks(tick);due=0;}
    }
    final void refreshAfter(long delay){
        if(!canAnimate())return;
        long target=SystemClock.uptimeMillis()+delay;
        if(due!=0&&due<=target)return;
        cancelTick();
        if(getHandler().postAtTime(tick,target))due=target;
    }
    private void changed(){
        if(canAnimate())invalidate();
        else cancelTick();
    }
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);focused=focus;changed();
    }
    @Override public void onVisibilityAggregated(boolean visible){
        super.onVisibilityAggregated(visible);shown=visible;changed();
    }
    @Override protected void onAttachedToWindow(){
        super.onAttachedToWindow();focused=hasWindowFocus();changed();
    }
    @Override protected void onDetachedFromWindow(){
        cancelTick();shown=focused=false;super.onDetachedFromWindow();
    }
}
