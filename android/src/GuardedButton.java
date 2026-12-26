package local.relay.voice;

import android.view.MotionEvent;
import android.widget.Button;
import java.util.function.BooleanSupplier;

/** Keep the original target through both immediate and deferred Android clicks. */
abstract class GuardedButton extends Button {
    final Main owner;
    private BooleanSupplier press;
    GuardedButton(Main owner){super(owner);this.owner=owner;}
    abstract BooleanSupplier snapshot();
    @Override public boolean onTouchEvent(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN)press=isEnabled()?snapshot():()->false;
        boolean handled=super.onTouchEvent(event);
        if(action==MotionEvent.ACTION_UP&&press!=null){
            // Button can post performClick after ACTION_UP. Expire the snapshot after that callback.
            BooleanSupplier finished=press;
            post(()->{if(press==finished)press=null;});
        }else if(!handled||action==MotionEvent.ACTION_CANCEL)press=null;
        return handled;
    }
    @Override public boolean performClick(){
        if(!isEnabled()||press!=null&&!press.getAsBoolean())return false;
        return super.performClick();
    }
    @Override protected void onDetachedFromWindow(){
        press=null;super.onDetachedFromWindow();
    }
}
