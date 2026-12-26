package local.relay.voice;

import android.view.*;
import android.widget.*;

/** Let the row's buttons own taps and the ScrollView own vertical drags. */
final class FavoriteSwipe extends FrameLayout {
    private final View row;
    private final TextView reveal;
    private final int slop,limit;
    private final Runnable remove;
    private float startX,startY;
    private boolean dragging,ignored;

    FavoriteSwipe(Main m,View row,Runnable remove,String action){
        super(m);
        this.row=row;this.remove=remove;
        slop=ViewConfiguration.get(m).getScaledTouchSlop();
        limit=m.dp(112);
        reveal=m.label(action,15,0xffffe1dc);
        reveal.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        reveal.setPadding(0,0,m.dp(12),0);
        reveal.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        reveal.setBackground(m.shape(remove==null?0xff374651:0xff8a3439,17));
        reveal.setVisibility(INVISIBLE);
        addView(reveal,-1,-1);addView(row,-1,-2);
    }
    private void reset(){
        dragging=false;
        row.setTranslationX(0);reveal.setVisibility(INVISIBLE);
    }
    private void track(MotionEvent e){
        float dx=startX-e.getX(),dy=Math.abs(e.getY()-startY);
        if(!dragging&&!ignored){
            if(Math.max(Math.abs(dx),dy)<=slop)return;
            if(Math.abs(dx)<1.5f*dy){ignored=true;return;}
            dragging=true;
            requestDisallowInterceptTouchEvent(true);
        }
        if(dragging){
            reveal.setVisibility(dx>0?VISIBLE:INVISIBLE);
            float distance=Math.min(Math.max(dx,0),remove==null?limit:getWidth());
            row.setTranslationX(-distance);
            reveal.setAlpha(distance>=threshold()?1f:.65f);
        }
    }
    private float threshold(){return Math.min(limit,getWidth()*.36f);}
    @Override public boolean onInterceptTouchEvent(MotionEvent e){
        switch(e.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                reset();ignored=false;startX=e.getX();startY=e.getY();break;
            case MotionEvent.ACTION_MOVE:track(e);break;
            case MotionEvent.ACTION_POINTER_DOWN:ignored=true;break;
        }
        return dragging;
    }
    @Override public boolean onTouchEvent(MotionEvent e){
        switch(e.getActionMasked()){
            case MotionEvent.ACTION_MOVE:track(e);break;
            case MotionEvent.ACTION_POINTER_DOWN:ignored=true;reset();break;
            case MotionEvent.ACTION_CANCEL:reset();break;
            case MotionEvent.ACTION_UP:
                boolean commit=dragging&&!ignored&&remove!=null&&startX-e.getX()>=threshold();
                reset();
                if(commit)post(()->{if(isAttachedToWindow()&&isShown())remove.run();});
                break;
        }
        return true;
    }
}
