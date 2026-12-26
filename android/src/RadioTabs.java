package local.relay.voice;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.view.*;
import android.widget.*;

/** The same four destinations in the Activity and its full-screen dialogs. */
final class RadioTabs {
    static final int HOME=0,FAVORITES=1,LOGBOOK=2,SETTINGS=3,TUNE=4;
    private static final String[] TITLES={"Home","Favorites","Logbook","Settings"};

    static LinearLayout home(Main m){return bar(m,HOME,true);}
    static LinearLayout bar(Main m,int active){return bar(m,active,false);}
    private static LinearLayout bar(Main m,int active,boolean radio){
        LinearLayout row=m.box(true);
        row.setBackgroundColor(m.card);row.setBaselineAligned(false);
        row.setPadding(m.dp(4),m.dp(3),m.dp(4),m.dp(3));
        for(int i=0;i<TITLES.length;i++){
            final int tab=i;
            boolean selected=i==active;
            int ink=selected?m.mint:0xffbfd0dc;
            Button b=radio&&i==LOGBOOK?m.journal.book:m.button(TITLES[i],m.card,ink);
            b.setTextColor(ink);b.setSelected(selected);b.setMaxLines(1);
            b.setStateListAnimator(null);b.setElevation(0);
            b.setBackground(m.shape(selected?0xff133d3a:m.card,14));
            b.setMinWidth(0);b.setMinimumWidth(0);b.setMinimumHeight(0);b.setMinHeight(0);
            b.setIncludeFontPadding(false);b.setGravity(Gravity.CENTER);
            b.setPadding(m.dp(2),m.dp(4),m.dp(2),m.dp(3));
            b.setTypeface(Typeface.DEFAULT_BOLD);m.fit(b,10,14);
            b.setCompoundDrawables(null,new Symbol(m,i,ink),null,null);
            b.setCompoundDrawablePadding(m.dp(3));
            b.setOnClickListener(v->navigate(m,tab));
            if(radio){
                if(i==FAVORITES)m.shortcuts=b;
                if(i==SETTINGS)m.route=b;
            }
            row.addView(b,new LinearLayout.LayoutParams(0,m.dp(52),1));
        }
        return row;
    }
    static void install(TabPage page,Main m,View content,View tabs){
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);
        root.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        root.addView(tabs,-1,-2);
        ScreenInsets.apply(root);
        root.setClickable(true);
        page.surface=root;
    }
    private static void navigate(Main m,int tab){
        Journal j=m.journal;
        if(m.held||m.dial.active||m.form!=null||!m.controls.owner.isEmpty()||
                tab!=HOME&&m.switching)return;
        if(tab==FAVORITES&&!m.shortcuts.isEnabled()){
            j.toast("Favorites unavailable during this operation");return;
        }
        if(tab==FAVORITES&&m.panel!=null&&m.panel.screen==0&&m.panel.tab==0)return;
        if(tab==SETTINGS&&m.panel==null&&j.page!=null&&j.page.page==SettingsPage.HOME)return;
        if(j.library!=null&&j.library.globe!=null){
            j.library.globe.dismiss();
            if(tab==LOGBOOK)return;
        }
        if(tab==LOGBOOK&&j.library!=null&&j.page==null&&m.panel==null&&
            j.library.contact.isEmpty()&&!j.library.reading&&!j.library.stationPage())return;
        Runnable change=()->{
            if(m.panel!=null)m.panel.dismiss();
            if(j.page!=null)j.page.dismiss();
            if(j.library!=null)j.library.dismiss();
            // Closing an in-window page releases its guards synchronously.
            if(m.isFinishing()||m.isDestroyed()||m.held||m.dial.active)return;
            switch(tab){
                case FAVORITES:m.groups.picker();break;
                case LOGBOOK:j.home();break;
                case SETTINGS:m.preferences();break;
                default:m.update();
            }
        };
        if(m.panel!=null)m.panel.leaveTab(change);else change.run();
    }
    static final class Symbol extends Drawable {
        final int type;
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path path=new Path();
        Symbol(Main m,int type,int color){
            this.type=type;
            int size=m.dp(type==TUNE?30:22);setBounds(0,0,size,size);
            paint.setColor(color);paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f);paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            if(type==HOME){
                path.moveTo(2,11);path.lineTo(12,2.5f);path.lineTo(22,11);
                path.moveTo(4.5f,9);path.lineTo(4.5f,21);path.lineTo(10,21);
                path.lineTo(10,14);path.lineTo(14,14);path.lineTo(14,21);
                path.lineTo(19.5f,21);path.lineTo(19.5f,9);
            }else if(type==FAVORITES){
                for(int i=0;i<10;i++){
                    double a=i*Math.PI/5-Math.PI/2;
                    float r=i%2==0?10.5f:5.4f;
                    float x=12+r*(float)Math.cos(a),y=12.5f+r*(float)Math.sin(a);
                    if(i==0)path.moveTo(x,y);else path.lineTo(x,y);
                }
                path.close();
            }
        }
        public void draw(Canvas c){
            int save=c.save();Rect bounds=getBounds();
            c.translate(bounds.left,bounds.top);c.scale(bounds.width()/24f,bounds.height()/24f);
            switch(type){
                case LOGBOOK:
                    c.drawRoundRect(4,3,20,21,2,2,paint);
                    c.drawLine(8,3,8,21,paint);c.drawLine(11,8,17,8,paint);c.drawLine(11,12,15,12,paint);break;
                case SETTINGS:
                    for(int i=0;i<3;i++){
                        int y=5+i*7,x=i==1?16:8;
                        c.drawLine(2,y,x-2.5f,y,paint);c.drawCircle(x,y,2.5f,paint);c.drawLine(x+2.5f,y,22,y,paint);
                    }break;
                case TUNE:
                    c.drawCircle(12,12,7,paint);c.drawLine(13,11,16.7f,7.3f,paint);
                    c.rotate(-135,12,12);
                    for(int i=0;i<13;i++){
                        if(i%2==0)c.drawLine(12,1,12,2.5f,paint);
                        else c.drawPoint(12,1.3f,paint);
                        c.rotate(22.5f,12,12);
                    }
                    break;
                default:c.drawPath(path,paint);
            }
            c.restoreToCount(save);
        }
        public void setAlpha(int alpha){paint.setAlpha(alpha);invalidateSelf();}
        public void setColorFilter(ColorFilter filter){paint.setColorFilter(filter);invalidateSelf();}
        public int getOpacity(){return PixelFormat.TRANSLUCENT;}
    }
}
