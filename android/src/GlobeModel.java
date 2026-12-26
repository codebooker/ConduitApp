package local.relay.voice;

import java.io.*;
import java.util.*;

/** One station per exact call for this operator, regardless of radio mode. */
final class GlobeModel {
    // NOAA fractional-year approximation, UTC. https://gml.noaa.gov/grad/solcalc/solareqns.PDF
    static Point sun(long millis){
        java.time.ZonedDateTime t=java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneOffset.UTC);
        double minutes=t.getHour()*60+t.getMinute()+t.getSecond()/60.0;
        double a=2*Math.PI*(t.getDayOfYear()-1+minutes/1440-.5)/t.toLocalDate().lengthOfYear();
        double correction=229.18*(.000075+.001868*Math.cos(a)-.032077*Math.sin(a)
            -.014615*Math.cos(2*a)-.040849*Math.sin(2*a));
        double dec=.006918-.399912*Math.cos(a)+.070257*Math.sin(a)-.006758*Math.cos(2*a)
            +.000907*Math.sin(2*a)-.002697*Math.cos(3*a)+.00148*Math.sin(3*a);
        return new Point(Math.toDegrees(dec),180-(minutes+correction)/4);
    }
    static class Point {
        final float x,y,z;
        Point(double lat,double lon){
            double phi=Math.toRadians(lat),lambda=Math.toRadians(lon);
            x=(float)(Math.cos(phi)*Math.sin(lambda));
            y=(float)Math.sin(phi);
            z=(float)(Math.cos(phi)*Math.cos(lambda));
        }
    }
    // Invert the orthographic projection once per gesture. Solve for the
    // camera from the original geographic point, never from rounded frames.
    static final class Anchor {
        final double latitude,longitude;
        private final double initial,side;
        double lat,lon;
        Anchor(double centerLat,double centerLon,double x,double y){
            initial=Math.toRadians(centerLat);
            double length=Math.max(1,Math.hypot(x,y));
            x/=length;y/=length;
            double z=Math.sqrt(Math.max(0,1-x*x-y*y));
            double forward=z*Math.cos(initial)+y*Math.sin(initial);
            side=Math.copySign(1,forward);
            latitude=Math.atan2(z*Math.sin(initial)-y*Math.cos(initial),Math.hypot(x,forward));
            longitude=Math.toRadians(centerLon)+Math.atan2(x,forward);
            lat=centerLat;lon=centerLon;
        }
        void move(double x,double y){
            double length=Math.max(1,Math.hypot(x,y));
            x/=length;y/=length;
            // North-up views cannot put a polar point farther sideways
            // than its latitude circle permits.
            double radius=Math.cos(latitude);
            if(radius<1e-7)return;
            x=Math.max(-radius,Math.min(radius,x));
            double z=Math.sqrt(Math.max(0,1-x*x-y*y));
            double forward=side*Math.sqrt(Math.max(0,radius*radius-x*x));
            double tilt=Math.atan2(y,z)+Math.atan2(Math.sin(latitude),forward);
            tilt=initial+Math.IEEEremainder(tilt-initial,2*Math.PI);
            lat=Math.max(-90,Math.min(90,Math.toDegrees(tilt)));
            lon=Math.IEEEremainder(Math.toDegrees(longitude-Math.atan2(x,forward)),360);
        }
    }
    static final class Camera {
        private float a,b,c,d;
        void center(double lat,double lon){
            a=(float)Math.cos(Math.toRadians(lon));b=(float)Math.sin(Math.toRadians(lon));
            c=(float)Math.cos(Math.toRadians(lat));d=(float)Math.sin(Math.toRadians(lat));
        }
        // Inverse orthographic projection into the packed 16 samples/degree mask.
        boolean landAt(byte[] mask,double x,double y){
            double z2=1-x*x-y*y;
            if(z2<0)return false;
            double z=Math.sqrt(z2),forward=y*d+z*c;
            double latitude=Math.toDegrees(Math.atan2(z*d-y*c,Math.sqrt(x*x+forward*forward)));
            double longitude=Math.toDegrees(Math.atan2(x*a+forward*b,forward*a-x*b));
            int row=Math.min(2879,(int)((latitude+90)*16)),col=Math.min(5759,(int)((longitude+180)*16));
            return (mask[row*720+(col>>3)]&(1<<(col&7)))!=0;
        }
        float geo(double lat,double lon,float[] xy,int i){
            double phi=Math.toRadians(lat),lambda=Math.toRadians(lon);
            return project((float)(Math.cos(phi)*Math.sin(lambda)),(float)Math.sin(phi),
                (float)(Math.cos(phi)*Math.cos(lambda)),xy,i);
        }
        float project(Point p,float[] xy,int i){return project(p.x,p.y,p.z,xy,i);}
        float project(float x,float y,float z,float[] xy,int i){
            float forward=z*a+x*b;
            xy[i]=x*a-z*b;
            xy[i+1]=forward*d-y*c;
            return forward*c+y*d;
        }
    }
    static final class Station {
        final String call;
        long latest;
        int count;
        String grid="";
        boolean manual,city;
        String label(){return city?"City estimate":grid;}
        Point point;
        Station(String call){this.call=call;}
        void locate(String saved,String estimate){locate(saved,estimate,"");}
        void locate(String saved,String estimate,String fallback){
            manual=Bearing.valid(saved);
            grid=manual?saved:Bearing.valid(estimate)?estimate:"";
            city=grid.isEmpty()&&fallback.startsWith("~")&&Bearing.valid(fallback.substring(1));
            if(city)grid=fallback.substring(1);
            if(grid.isEmpty())point=null;
            else{Bearing p=new Bearing(grid);point=new Point(p.lat,p.lon);}
        }
        boolean coarse(){return !manual&&grid.length()==4&&call.matches("[A-Z0-9]{3,15}");}
        static boolean improves(String current,String incoming){
            return Bearing.valid(incoming)&&(!Bearing.valid(current)||incoming.length()>current.length());
        }
        boolean eligible(){return (point==null||city)&&call.matches("[A-Z0-9]{3,15}");}
    }
    final Map<String,Station> stations=new LinkedHashMap<>();
    int total,unresolved;
    void add(String operator,String mine,String peer,boolean saved,boolean sent,long time){
        String call=peer.trim().toUpperCase(Locale.ROOT);
        if(!(saved||sent)||operator.isEmpty()||!operator.equalsIgnoreCase(mine.trim())||operator.equalsIgnoreCase(call))return;
        total++;
        if(!Contact.valid(call)){unresolved++;return;}
        Station station=stations.computeIfAbsent(call,Station::new);
        station.count++;station.latest=Math.max(time,station.latest);
    }
    // Worker-owned summary of the last successful widget publication.
    // Keep neither a bitmap nor a copy of the logbook. Repeated grids
    // matter because accessibility announces the mapped station count.
    static final class WidgetFrame {
        final long time;
        final String origin;
        final boolean hidden;
        final int[] ids;
        final List<String> grids=new ArrayList<>();
        WidgetFrame(long time,String origin,boolean hidden,int[] ids){
            this.time=time;this.origin=origin;this.hidden=hidden;this.ids=ids.clone();
        }
        boolean unchanged(WidgetFrame previous){
            // Five minutes moves the day/night boundary by about 3 pixels.
            // This is a reuse limit, never a timer that wakes the phone.
            return previous!=null&&time>=previous.time&&time-previous.time<300000L
                &&hidden==previous.hidden&&origin.equals(previous.origin)
                &&Arrays.equals(ids,previous.ids)&&grids.equals(previous.grids);
        }
    }
    static Point[] land(InputStream source)throws IOException{
        ArrayList<Point> points=new ArrayList<>(22000);
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(source))){
            for(int i;(i=in.read())!=-1;){
                double lat=(short)(i*256+in.readUnsignedByte())/100.0,lon=in.readShort()/100.0;
                if(Math.abs(lat)>90||Math.abs(lon)>180||points.size()>=50000)throw new IOException("Land data");
                points.add(new Point(lat,lon));
            }
        }
        return points.toArray(new Point[0]);
    }
}
