package local.relay.voice;

import android.graphics.*;
import local.relay.voice.GlobeModel.Point;
import android.view.*;
import java.util.*;
import static local.relay.voice.GlobeModel.*;

/** Orthographic globe with fixed geographic samples and no remote tiles. */
final class GlobeView extends ScheduledView {
    final GlobePage page;
    final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    final GlobeModel.Camera camera=new GlobeModel.Camera();
    final float unit;
    private Point[] land=new Point[0];
    private final Point[] lines=new Point[11*121];
    private final float[] mesh=new float[lines.length*4],xy=new float[2];
    private float[] dots=new float[0];
    private final float[] stars=new float[192];
    private float cx,cy,r;
    private Shader sea,rim,glow;
    private double lon=-48,lat=24;
    private long last;
    private float startX,startY;
    private double initialLat,initialLon;
    private boolean moved;
    boolean rotate=android.animation.ValueAnimator.areAnimatorsEnabled();
    Station selected;
    byte[] coast;
    private float zoom=1;
    private GlobeModel.Anchor anchor;
    private boolean multi;
    private float initialZoom;
    private double initialSpan;
    private void pinch(MotionEvent event){
        multi=true;moved=true;
        int action=event.getActionMasked();
        if(event.getPointerCount()!=2||action==MotionEvent.ACTION_POINTER_UP||
                action==MotionEvent.ACTION_CANCEL){anchor=null;return;}
        float x=(event.getX(0)+event.getX(1))*.5f-cx;
        float y=(event.getY(0)+event.getY(1))*.5f-cy;
        double span=Math.hypot(event.getX(0)-event.getX(1),event.getY(0)-event.getY(1));
        if(anchor==null){
            if(span<unit*12)return;
            initialZoom=zoom;initialSpan=span;
            anchor=new GlobeModel.Anchor(lat,lon,x/r,y/r);
            return;
        }
        float target=(float)Math.max(1,Math.min(32,initialZoom*span/initialSpan));
        if(target!=zoom){zoom=target;resize(getWidth(),getHeight());}
        anchor.move(x/r,y/r);lat=anchor.lat;lon=anchor.lon;
        invalidate();
    }

    private final Path shadow=new Path();
    private long minute=Long.MIN_VALUE;
    private Point sun;
    void zoom(float factor){
        page.centered=true;page.spin(false);
        zoom=Math.max(1,Math.min(32,zoom*factor));
        resize(getWidth(),getHeight());
        invalidate();
    }
    private void daylight(Canvas canvas){
        long clock=System.currentTimeMillis()/60000;
        if(clock!=minute){minute=clock;sun=GlobeModel.sun(clock*60000);}
        float z=camera.project(sun,xy,0);
        canvas.save();canvas.translate(cx,cy);
        canvas.rotate((float)Math.toDegrees(Math.atan2(xy[1],xy[0])));
        // In this frame the sun is to the right. The projected
        // terminator is a half ellipse with signed width -z*r.
        shadow.rewind();shadow.moveTo(0,-r);
        for(int i=1;i<=180;i++){
            double a=Math.toRadians(i);
            shadow.lineTo(-z*r*(float)Math.sin(a),-r*(float)Math.cos(a));
        }
        p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.1f*unit);
        p.setColor(0xaaffcd80);canvas.drawPath(shadow,p);
        shadow.arcTo(-r,-r,r,r,90,180,false);shadow.close();
        p.setStyle(Paint.Style.FILL);p.setColor(0x99021027);canvas.drawPath(shadow,p);
        canvas.restore();
    }
    private final float[] box=new float[10];
    private void grids(Canvas canvas){
        int step=zoom>=11?1:10;
        double reach=Math.toDegrees(Math.asin(Math.min(1,Math.hypot(cx,cy)/r)))+step*2;
        p.setTextSize(12*unit);p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        for(int y=-90;y<90;y+=step){
            if(Math.abs(y+step*.5-lat)>reach)continue;
            double cos=Math.cos(Math.toRadians(y+step*.5));
            for(int x=-180;x<180;x+=2*step){
                if(Math.abs(Math.IEEEremainder(x+step-lon,360))*cos>reach*2)continue;
                if(camera.geo(y+step*.5,x+step,xy,0)<.35)continue;
                float u=cx+xy[0]*r,v=cy+xy[1]*r;
                if(Math.abs(u-cx)>cx+r*.04*step||Math.abs(v-cy)>cy+r*.04*step)continue;
                camera.geo(y,x,box,0);camera.geo(y,x+2*step,box,2);
                camera.geo(y+step,x+2*step,box,4);camera.geo(y+step,x,box,6);
                for(int i=0;i<8;i+=2){box[i]=cx+box[i]*r;box[i+1]=cy+box[i+1]*r;}
                box[8]=box[0];box[9]=box[1];
                p.setColor(0x739cddf2);p.setStrokeWidth(.7f*unit);
                for(int i=0;i<8;i+=2)canvas.drawLine(box[i],box[i+1],box[i+2],box[i+3],p);
                float width=(step==1?38:23)*unit;
                if(u<width/2||u>2*cx-width/2||v<10*unit||v>2*cy-10*unit||
                    Math.hypot(box[0]-box[2],box[1]-box[3])<width||
                    Math.hypot(box[0]-box[6],box[1]-box[7])<18*unit)continue;
                if(step==1&&r*.01745f>42*unit)v-=r*.005f;
                String label=Bearing.locator(y+step*.5,x+step).substring(0,step==1?4:2);
                p.setColor(0xda092032);canvas.drawRoundRect(u-width/2,v-8*unit,u+width/2,v+8*unit,4*unit,4*unit,p);
                p.setColor(0xffcef2ff);canvas.drawText(label,u,v+4*unit,p);
            }
        }
        p.setTextAlign(Paint.Align.LEFT);p.setTypeface(null);
    }
    Point home;
    GlobeView(GlobePage page){
        super(page.m);this.page=page;
        unit=getResources().getDisplayMetrics().density;
        setClickable(true);
        setContentDescription("Contact globe. Drag to turn or choose Stations to browse by call sign.");
        int k=0;
        for(int i=-60;i<=60;i+=30)for(int j=-180;j<=180;j+=3)lines[k++]=new Point(i,j);
        for(int i=0;i<180;i+=30)for(int j=-180;j<=180;j+=3)lines[k++]=new Point(j,i);
        Random random=new Random(831);
        for(int i=0;i<stars.length;i++)stars[i]=random.nextFloat();
    }
    void land(Point[] data){land=data;dots=new float[Math.max(66000,land.length*2)];invalidate();}
    void center(String grid){
        Bearing b=new Bearing(grid);lat=b.lat;lon=b.lon;invalidate();
    }
    @Override protected void onSizeChanged(int w,int h,int ow,int oh){
        resize(w,h);
    }
    private void resize(int w,int h){
        cx=w*.5f;cy=h*.5f;r=Math.min(cx,cy)*.895f*zoom;
        if(r<=0)return;
        sea=new RadialGradient(cx-r*.34f,cy-r*.46f,r*1.48f,new int[]{0xff195773,0xff0e344e,0xff061522},null,Shader.TileMode.CLAMP);
        rim=new RadialGradient(cx,cy,r,new int[]{0,0x005ddfff,0x4055d4fc,0xaa98f4ff},new float[]{0,.84f,.986f,1},Shader.TileMode.CLAMP);
        glow=new RadialGradient(cx,cy,r*1.115f,new int[]{0x0067ddfa,0x3351d8ff,0x0051d8ff},new float[]{0,.892f,1},Shader.TileMode.CLAMP);
    }
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);last=0;
    }
    @Override public void onVisibilityAggregated(boolean visible){
        super.onVisibilityAggregated(visible);last=0;
    }
    @Override protected void onDraw(Canvas canvas){
        if(r<=0)return;
        long now=android.os.SystemClock.uptimeMillis();
        // GlobeView's 2 degrees per second, with a bounded step on resume.
        if(rotate&&canAnimate()){
            if(last!=0)lon=(lon+Math.min(100,now-last)*.002+540)%360-180;
            last=now;refreshAfter(40);
        }else {
            last=0;
            refreshAfter(60000-System.currentTimeMillis()%60000);
        }
        camera.center(lat,lon);
        p.setColor(0x668bb9cf);p.setStrokeWidth(unit);
        for(int i=0;i<stars.length;i+=2)canvas.drawPoint(stars[i]*cx*2,stars[i+1]*cy*2,p);
        p.setColor(Color.WHITE);p.setShader(glow);canvas.drawCircle(cx,cy,r*1.115f,p);
        p.setShader(sea);canvas.drawCircle(cx,cy,r,p);p.setShader(null);
        int n=0;float x=0,y=0;
        boolean front=false;
        for(int i=0;i<lines.length;i++){
            boolean visible=camera.project(lines[i],xy,0)>0;
            float u=cx+xy[0]*r,v=cy+xy[1]*r;
            if(front&&visible&&i%121!=0){mesh[n++]=x;mesh[n++]=y;mesh[n++]=u;mesh[n++]=v;}
            x=u;y=v;front=visible;
        }
        p.setColor(0x385cabc8);p.setStrokeWidth(.6f*unit);canvas.drawLines(mesh,0,n,p);
        n=0;
        if(zoom>=2&&coast!=null){
            float pitch=Math.max(3.6f*unit,Math.max(cx,cy)/90);
            for(float py=pitch/2;py<2*cy;py+=pitch)for(float px=pitch/2;px<2*cx;px+=pitch){
                if(camera.landAt(coast,(px-cx)/r,(py-cy)/r)){dots[n++]=px;dots[n++]=py;}
            }
            p.setStrokeWidth(pitch*.72f);
        }else{
            for(Point point:land)if(camera.project(point,xy,0)>0){
                dots[n++]=cx+xy[0]*r;dots[n++]=cy+xy[1]*r;
            }
            p.setStrokeWidth(Math.max(1,r*.0094f));
        }p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(0xff54bda9);canvas.drawPoints(dots,0,n,p);p.setStrokeCap(Paint.Cap.BUTT);
        p.setColor(Color.WHITE);p.setShader(rim);canvas.drawCircle(cx,cy,r,p);p.setShader(null);
        daylight(canvas);
        if(zoom>=1.7f)grids(canvas);
        if(home!=null)pin(canvas,home,0xff8edaff,true);
        for(Station s:page.stations)if(s.point!=null&&s!=selected)pin(canvas,s.point,0xffffba52,false);
        if(selected!=null&&selected.point!=null)pin(canvas,selected.point,0xffffd574,true);
    }
    private void pin(Canvas c,Point point,int color,boolean ring){
        if(camera.project(point,xy,0)<0)return;
        float x=cx+xy[0]*r,y=cy+xy[1]*r;
        p.setColor((color&0xffffff)|0x44000000);c.drawCircle(x,y,unit*(ring?12:8),p);
        if(ring){
            p.setColor(color);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(unit*1.2f);
            c.drawCircle(x,y,unit*10,p);p.setStyle(Paint.Style.FILL);
        }
        p.setColor(0xff172432);c.drawCircle(x,y,unit*5,p);
        p.setColor(color);c.drawCircle(x,y,unit*3.6f,p);
        p.setColor(Color.WHITE);c.drawCircle(x,y,unit*1.4f,p);
    }
    @Override public boolean performClick(){super.performClick();page.list(false);return true;}
    @Override public boolean onTouchEvent(MotionEvent e){
        if(r<=0)return false;
        if(e.getActionMasked()==MotionEvent.ACTION_DOWN){
            multi=false;anchor=null;page.centered=true;
        }
        if(e.getPointerCount()>1){pinch(e);return true;}
        // The surviving finger may be either pointer. A pinch is one
        // gesture through the last lift and must never turn into a tap.
        if(multi)return true;
        float dx=e.getX()-startX,dy=e.getY()-startY;
        switch(e.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                page.spin(false);startX=e.getX();startY=e.getY();initialLat=lat;initialLon=lon;moved=false;return true;
            case MotionEvent.ACTION_MOVE:
                if(!moved&&Math.hypot(dx,dy)<ViewConfiguration.get(getContext()).getScaledTouchSlop())return true;
                moved=true;lat=Math.max(-90,Math.min(90,initialLat+dy/r*65));
                lon=Math.IEEEremainder(initialLon-dx/r*65/Math.max(.1,Math.cos(Math.toRadians(initialLat))),360);invalidate();return true;
            case MotionEvent.ACTION_UP:
                if(!moved){
                    ArrayList<Station> hits=new ArrayList<>();
                    for(Station s:page.stations)if(s.point!=null&&camera.project(s.point,xy,0)>=0&&
                        Math.hypot(cx+xy[0]*r-e.getX(),cy+xy[1]*r-e.getY())<=19*unit)hits.add(s);
                    if(hits.size()==1)page.select(hits.get(0));
                    else if(!hits.isEmpty())page.nearby(hits);
                }
                return true;
            default:return true;
        }
    }
}
