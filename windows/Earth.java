package local.relay.voice;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.io.*;
import java.util.*;
import java.util.List;

// Windows renderer for the same orthographic camera, daylight and grid levels as GlobeView.
final class Earth extends JComponent {
    final World world;
    final GlobeModel.Camera cam=new GlobeModel.Camera();
    final GlobeModel.Point[] points;
    final float[] pos=new float[2];
    final Map<Point,String> pins=new HashMap<>();
    double lat=30,lon=-80,zoom=1;
    float cx,cy,r;
    boolean rotate;
    MapBorders borders;
    record Speaker(String call,String grid,boolean approximate,String city){
        Speaker(String call,String grid,boolean approximate){this(call,grid,approximate,"");}
        String label(){return city.isEmpty()?(approximate?"≈ ":"")+grid:"City estimate";}
    }
    record View(double lat,double lon,double zoom){}
    Speaker speaker;
    View original,from,to;
    long motionStart,visibleAt=Long.MIN_VALUE,drawAt=Long.MIN_VALUE;
    boolean manual;
    View view(){return new View(lat,lon,zoom);}
    String homeGrid(){return Contacts.upper(world.home);}
    static GlobeModel.Point location(String grid){
        var p=new Bearing(grid);return new GlobeModel.Point(p.lat,p.lon);
    }
    static View frame(String home,String remote,double scale){
        var p=new Bearing(remote);
        if(!Bearing.valid(home))return new View(p.lat,p.lon,scale);
        // The normalized sum bisects the shorter arc, including across the date line.
        var a=location(home);var b=location(remote);
        double x=a.x+b.x,y=a.y+b.y,z=a.z+b.z;
        double length=Math.sqrt(x*x+y*y+z*z);
        if(length<1e-6)return new View(0,Math.IEEEremainder(p.lon+90,360),1);
        // Favor the speaker, using only the spare room after fitting both pins.
        double half=Math.acos(Math.min(1,length/2));
        double extent=Math.sin(half);
        double fitted=Math.max(1,Math.min(scale,1.01/Math.max(.001,extent)));
        double offset=Math.min(.22*half,Math.max(0,Math.asin(Math.min(1,1.01/fitted))-half));
        if(offset>0&&extent>1e-6){
            double shift=length*Math.tan(offset)/(2*extent);
            x+=(b.x-a.x)*shift;y+=(b.y-a.y)*shift;z+=(b.z-a.z)*shift;
        }
        return new View(Math.toDegrees(Math.atan2(y,Math.hypot(x,z))),Math.toDegrees(Math.atan2(x,z)),
            fitted);
    }
    void takeControl(){original=from=to=null;manual=speaker!=null;}
    void follow(Speaker next,long now){
        if(Objects.equals(speaker,next))return;
        boolean changed=next==null||speaker==null||!next.call.equals(speaker.call);
        if(speaker==null&&next!=null&&to!=null)original=to;
        speaker=next;
        world.showSpeaker();
        if(changed)manual=false;
        visibleAt=drawAt=Long.MIN_VALUE;
        if(next==null){
            to=original;original=null;
        }else if(!manual){
            if(original==null)original=view();
            to=frame(homeGrid(),next.grid,Math.min(32,original.zoom*1.28));
        }
        from=view();motionStart=now;repaint();
    }
    void animate(long now){
        if(to==null)return;
        double t=Math.clamp((now-motionStart)/520_000_000.0,0,1);
        double ease=t*t*(3-2*t);
        lat=from.lat+(to.lat-from.lat)*ease;
        lon=from.lon+Math.IEEEremainder(to.lon-from.lon,360)*ease;
        zoom=from.zoom+(to.zoom-from.zoom)*ease;
        if(t>=1){lat=to.lat;lon=to.lon;zoom=to.zoom;to=from=null;}
    }
    String onlyGrid;
    GlobeModel.Anchor anchor;
    Earth(World world)throws IOException{
        this.world=world;
        try(var input=getClass().getResourceAsStream("/earth.dat")){points=GlobeModel.land(input);}
        setToolTipText("");setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        var mouse=new MouseAdapter(){
            public void mousePressed(MouseEvent e){
                anchor=new GlobeModel.Anchor(lat,lon,(e.getX()-cx)/r,(e.getY()-cy)/r);
            }
            public void mouseDragged(MouseEvent e){
                if(anchor==null)return;
                takeControl();rotate=false;
                anchor.move((e.getX()-cx)/r,(e.getY()-cy)/r);
                lat=anchor.lat;lon=anchor.lon;repaint();
            }
            public void mouseClicked(MouseEvent e){
                String name=nearest(e);
                if(name!=null)JOptionPane.showMessageDialog(Earth.this,name,"Station",JOptionPane.PLAIN_MESSAGE);
                else if(e.getClickCount()==2)zoom(2);
            }
            public void mouseWheelMoved(MouseWheelEvent e){zoom(Math.pow(2,-e.getPreciseWheelRotation()*.5));}
        };
        addMouseListener(mouse);addMouseMotionListener(mouse);addMouseWheelListener(mouse);
        Skin.whileDisplayable(this,new javax.swing.Timer(33,e->{
            if(!isShowing())return;
            if(rotate&&(speaker==null||manual)&&to==null){lon=Math.IEEEremainder(lon+.066,360);repaint();}
            if(to!=null||speaker!=null){animate(System.nanoTime());repaint();}
        }));
        Skin.whileDisplayable(this,new javax.swing.Timer(60000,e->{if(isShowing())repaint();}));
    }
    void zoom(double factor){takeControl();rotate=false;zoom=Math.clamp(zoom*factor,1,32);repaint();}
    String nearest(MouseEvent e){
        String result=null;double best=14;
        for(var pin:pins.entrySet()){
            double d=pin.getKey().distance(e.getPoint());if(d<best){best=d;result=pin.getValue();}
        }
        return result;
    }
    public String getToolTipText(MouseEvent e){
        String name=nearest(e);return name==null?"Drag to rotate  ·  Scroll to zoom":name;
    }
    void sphere(Graphics2D g,float radius,Paint paint){
        g.setPaint(paint);g.fill(new Ellipse2D.Float(cx-radius,cy-radius,2*radius,2*radius));
    }
    void daylight(Graphics2D g){
        var sun=GlobeModel.sun(System.currentTimeMillis());
        float depth=cam.project(sun,pos,0);
        Graphics2D copy=(Graphics2D)g.create();
        copy.translate(cx,cy);copy.rotate(Math.atan2(pos[1],pos[0]));
        Path2D shadow=new Path2D.Float();shadow.moveTo(0,-r);
        for(int i=1;i<=180;i++){
            double a=Math.toRadians(i);shadow.lineTo(-depth*r*Math.sin(a),-r*Math.cos(a));
        }
        copy.setColor(new Color(0xaaffcd80,true));copy.setStroke(new BasicStroke(1.1f));copy.draw(shadow);
        for(int i=1;i<=180;i++){
            double a=Math.toRadians(i);shadow.lineTo(-r*Math.sin(a),r*Math.cos(a));
        }
        shadow.closePath();copy.setColor(new Color(0x99021027,true));copy.fill(shadow);copy.dispose();
    }
    void mesh(Graphics2D g){
        g.setColor(new Color(0x385cabc8,true));g.setStroke(new BasicStroke(.7f));
        for(int line=-5;line<=12;line++){
            Path2D path=new Path2D.Float();boolean visible=false;
            for(int k=0;k<=120;k++){
                double a=line<=-1?(line+3)*30:k*1.5-90,b=line<=-1?k*3-180:line*30;
                if(cam.geo(a,b,pos,0)<=0){visible=false;continue;}
                float x=cx+pos[0]*r,y=cy+pos[1]*r;
                if(visible)path.lineTo(x,y);else path.moveTo(x,y);visible=true;
            }
            g.draw(path);
        }
    }
    void grids(Graphics2D g){
        int step=zoom>=11?1:10;
        double reach=Math.toDegrees(Math.asin(Math.min(1,Math.hypot(cx,cy)/r)))+step*2;
        float[] box=new float[8];g.setFont(new Font("Segoe UI",Font.BOLD,12));
        var taken=new ArrayList<Rectangle>();
        for(int y=-90;y<90;y+=step){
            if(Math.abs(y+step*.5-lat)>reach)continue;
            for(int x=-180;x<180;x+=2*step){
                if(Math.abs(Math.IEEEremainder(x+step-lon,360))*Math.cos(Math.toRadians(y+step*.5))>reach*2)continue;
                if(cam.geo(y+step*.5,x+step,pos,0)<.35)continue;
                int u=Math.round(cx+pos[0]*r),v=Math.round(cy+pos[1]*r);
                cam.geo(y,x,box,0);cam.geo(y,x+2*step,box,2);cam.geo(y+step,x+2*step,box,4);cam.geo(y+step,x,box,6);
                var cell=new Path2D.Float();
                for(int j=0;j<8;j+=2){
                    float a=cx+r*box[j],b=cy+r*box[j+1];
                    if(j==0)cell.moveTo(a,b);else cell.lineTo(a,b);
                }
                cell.closePath();g.setColor(new Color(0x639cddf2,true));g.draw(cell);
                int w=step==1?42:28;
                if(step==1&&r*.01745f>42)v-=Math.round(r*.005f);
                Rectangle rect=new Rectangle(u-w/2,v-9,w,18);
                if(!getVisibleRect().contains(rect)||!cell.getBounds().contains(rect)||taken.stream().anyMatch(rect::intersects))continue;
                taken.add(rect);
                String text=Bearing.locator(y+step*.5,x+step).substring(0,step==1?4:2);
                g.setColor(new Color(0xda092032,true));g.fillRoundRect(rect.x,rect.y,w,18,7,7);
                g.setColor(new Color(0xcef2ff));g.drawString(text,u-g.getFontMetrics().stringWidth(text)/2,v+4);
            }
        }
    }
    void pin(Graphics2D g,String label,String grid,boolean home){
        if(!Bearing.valid(grid))return;
        var p=new Bearing(grid);if(cam.geo(p.lat,p.lon,pos,0)<0)return;
        int x=Math.round(cx+r*pos[0]),y=Math.round(cy+r*pos[1]);
        pins.merge(new Point(x,y),label+"  ·  "+world.pinLabel(label,grid),(a,b)->a+" / "+b);
        Color color=new Color(home?0x8edaff:0xffba52);
        g.setColor(new Color((color.getRGB()&0xffffff)|0x44000000,true));int size=home?12:9;
        g.fillOval(x-size,y-size,size*2,size*2);g.setColor(color);g.setStroke(new BasicStroke(1.4f));
        if(home)g.drawOval(x-size,y-size,size*2,size*2);
        g.setColor(new Color(0x172432));g.fillOval(x-6,y-6,12,12);g.setColor(color);g.fillOval(x-4,y-4,8,8);
        g.setColor(Color.WHITE);g.fillOval(x-2,y-2,4,4);
    }
    QuadCurve2D.Double route(String home,String remote){
        if(!Bearing.valid(home)||home.equals(remote))return null;
        var a=location(home);var b=location(remote);
        if(cam.project(a,pos,0)<-1e-6)return null;
        double x=cx+r*pos[0],y=cy+r*pos[1];
        if(cam.project(b,pos,0)<-1e-6)return null;
        double dx=cx+r*pos[0]-x,dy=cy+r*pos[1]-y;
        if(Math.hypot(dx,dy)<12)return null;
        // Keep the bend on the same side as the camera settles at the midpoint.
        double bend=Math.copySign(.32,Math.IEEEremainder(new Bearing(remote).lon-new Bearing(home).lon,360));
        return new QuadCurve2D.Double(x+dx,y+dy,x+dx*.5+dy*bend,y+dy*.5-dx*bend,x,y);
    }
    static double ease(double t){
        t=Math.clamp(t,0,1);
        return t*t*(3-2*t);
    }
    static QuadCurve2D.Double prefix(QuadCurve2D.Double path,double t){
        // Subdivide the current projection so the advancing tip stays on the arc during rotation.
        double x=path.x1+t*(path.ctrlx-path.x1),y=path.y1+t*(path.ctrly-path.y1);
        double u=path.ctrlx+t*(path.x2-path.ctrlx),v=path.ctrly+t*(path.y2-path.ctrly);
        return new QuadCurve2D.Double(path.x1,path.y1,x,y,x+t*(u-x),y+t*(v-y));
    }
    double reveal(long now){
        if(cam.project(location(speaker.grid),pos,0)<0||Math.abs(pos[0]*r)>cx||Math.abs(pos[1]*r)>cy)return 0;
        if(visibleAt==Long.MIN_VALUE)visibleAt=now;
        return ease((now-visibleAt)/220_000_000.0);
    }
    void drawLink(Graphics2D g,String home,long now){
        var path=route(home,speaker.grid);
        if(path==null)return;
        if(drawAt==Long.MIN_VALUE)drawAt=now;
        double t=ease((now-drawAt)/680_000_000.0);
        if(t<=0)return;
        if(t<1)path=prefix(path,t);
        g.setStroke(new BasicStroke(3.5f));g.setColor(new Color(0x58031b24,true));g.draw(path);
        g.setStroke(new BasicStroke(1.45f));g.setColor(new Color(0xe156e6d1,true));g.draw(path);
        if(t<1){
            float x=(float)path.x2,y=(float)path.y2;
            int alpha=(int)(255*Math.min(1,(1-t)*7));
            g.setPaint(new RadialGradientPaint(x,y,9,new float[]{0,.26f,1},new Color[]{
                new Color(228,255,252,alpha),new Color(93,255,221,alpha),new Color(62,255,210,0)}));
            g.fill(new Ellipse2D.Float(x-9,y-9,18,18));
        }
    }
    void livePin(Graphics2D g,long now){
        var p=new Bearing(speaker.grid);
        if(cam.geo(p.lat,p.lon,pos,0)<0)return;
        int x=Math.round(cx+r*pos[0]),y=Math.round(cy+r*pos[1]);
        var point=new Point(x,y);
        String label="Receiving "+speaker.call+"  ·  "+speaker.label()+(speaker.city.isEmpty()?"":" · "+speaker.city);
        pins.merge(point,label,(old,live)->live+" / "+old);
        double phase=((now-visibleAt)%1_450_000_000L)/1_450_000_000.0;
        var mint=new Color(0x53ffcf);
        g.setPaint(new RadialGradientPaint(x,y,22,new float[]{0,.45f,1},new Color[]{
            new Color(0xb837efc2,true),new Color(0x6037efc2,true),new Color(0x0037efc2,true)}));
        g.fillOval(x-22,y-22,44,44);
        double radius=9+14*phase;
        g.setStroke(new BasicStroke(2f));
        g.setColor(new Color(83,255,207,(int)(220*(1-phase))));
        g.draw(new Ellipse2D.Double(x-radius,y-radius,2*radius,2*radius));
        g.setColor(new Color(0x062b34));g.fillOval(x-8,y-8,16,16);
        g.setColor(mint);g.fillOval(x-6,y-6,12,12);
        g.setColor(Color.WHITE);g.fillOval(x-3,y-3,6,6);
    }
    protected void paintComponent(Graphics raw){
        render(raw,System.nanoTime());
    }
    void render(Graphics raw,long now){
        cx=getWidth()/2f;cy=getHeight()/2f;r=(float)(Math.min(cx,cy)*.895*zoom);if(r<4)return;
        Graphics2D g=(Graphics2D)raw.create();g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
        cam.center(lat,lon);
        var random=new Random(91);g.setColor(new Color(0x668bb9cf,true));
        for(int i=0;i<180;i++)g.fillRect(random.nextInt(getWidth()),random.nextInt(getHeight()),1,1);
        sphere(g,r*1.115f,new RadialGradientPaint(cx,cy,r*1.115f,new float[]{0,.892f,1},new Color[]{new Color(0x0067ddfa,true),new Color(0x3351d8ff,true),new Color(0x0051d8ff,true)}));
        sphere(g,r,new RadialGradientPaint(cx-r*.34f,cy-r*.46f,r*1.48f,new float[]{0,.5f,1},new Color[]{new Color(0x195773),new Color(0x0e344e),new Color(0x061522)}));
        boolean political=onlyGrid==null&&world.book.ui.prefs.getBoolean("mapBorders",false);
        if(!political)mesh(g);
        g.setColor(new Color(0x54bda9));
        var dot=new Ellipse2D.Float();
        if(zoom<2){
            float d=Math.max(1,r*.0094f);
            for(var point:points)if(cam.project(point,pos,0)>0){
                dot.setFrame(cx+pos[0]*r-d/2,cy+pos[1]*r-d/2,d,d);g.fill(dot);
            }
        }else{
            float pitch=Math.max(3.6f,Math.max(cx,cy)/90);
            for(float y=pitch/2;y<2*cy;y+=pitch)for(float x=pitch/2;x<2*cx;x+=pitch)
                if(cam.landAt(world.land,(x-cx)/r,(y-cy)/r)){dot.setFrame(x-pitch*.36,y-pitch*.36,pitch*.72,pitch*.72);g.fill(dot);}
        }
        sphere(g,r,new RadialGradientPaint(cx,cy,r,new float[]{0,.84f,.986f,1},new Color[]{new Color(0,true),new Color(0x005ddfff,true),new Color(0x4055d4fc,true),new Color(0xaa98f4ff,true)}));
        daylight(g);
        if(political){
            if(borders==null)borders=new MapBorders();
            borders.paint(g,this);
        }else if(zoom>=1.7)grids(g);
        pins.clear();
        if(onlyGrid!=null){pin(g,"Caller",onlyGrid,false);g.dispose();return;}
        String home=homeGrid();
        double opacity=speaker==null?0:reveal(now);
        if(opacity>=1)drawLink(g,home,now);
        pin(g,"Home",home,true);
        pin(g,"Target",Contacts.upper(world.other),false);
        for(var entry:world.stations().entrySet())if(Bearing.valid(entry.getValue())&&(speaker==null||!speaker.call.equals(entry.getKey())))pin(g,entry.getKey(),entry.getValue(),false);
        if(opacity>0){
            g.setComposite(AlphaComposite.SrcOver.derive((float)opacity));
            livePin(g,now);
        }
        g.dispose();
    }
}
