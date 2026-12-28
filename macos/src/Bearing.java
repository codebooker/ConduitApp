package local.relay.voice;
import java.util.Locale;
final class Bearing {
    final double lat,lon;
    static boolean valid(String s){return s.matches("[A-R]{2}[0-9]{2}([A-X]{2})?");}
    static String locator(double lat,double lon){
        if(!(Math.abs(lat)<=90&&Math.abs(lon)<=180))throw new IllegalArgumentException();
        // Each field spans 240 subsquares on each axis. Clamp the last
        // cell at the north pole and the eastern edge of the map.
        int x=Math.min(4319,(int)Math.floor(lon*12+2160));
        int y=Math.min(4319,(int)Math.floor(lat*24+2160));
        return new String(new char[]{(char)('A'+x/240),(char)('A'+y/240),
            (char)('0'+x/24%10),(char)('0'+y/24%10),
            (char)('A'+x%24),(char)('A'+y%24)});
    }
    Bearing(String s){
        s=s.trim().toUpperCase(Locale.ROOT);
        if(!valid(s))throw new IllegalArgumentException();
        lon=-180+20*(s.charAt(0)-'A')+2*(s.charAt(2)-'0')+(s.length()==4?1:(s.charAt(4)-'A'+.5)/12);
        lat=-90+10*(s.charAt(1)-'A')+(s.charAt(3)-'0')+(s.length()==4?.5:(s.charAt(5)-'A'+.5)/24);
    }
    static String summary(String from,String to,boolean miles){
        if(from.startsWith(to)||to.startsWith(from))return "Same grid area";
        double[] p=path(from,to);
        String direction="";
        if(!Double.isNaN(p[0])){
            String[] points={"N","NE","E","SE","S","SW","W","NW"};
            direction=(Math.round(p[0])%360)+"° "+points[(int)((p[0]+22.5)/45)%8]+"   ·   ";
        }
        return direction+"≈ "+Math.round(p[1]*(miles?.621371:1))+(miles?" mi":" km");
    }
    static double[] path(String one,String two){
        Bearing a=new Bearing(one),b=new Bearing(two);
        double x=Math.toRadians(a.lat),y=Math.toRadians(b.lat),d=Math.toRadians(b.lon-a.lon);
        double east=Math.sin(d)*Math.cos(y),north=Math.cos(x)*Math.sin(y)-Math.sin(x)*Math.cos(y)*Math.cos(d);
        double angle=Math.atan2(Math.hypot(east,north),Math.sin(x)*Math.sin(y)+Math.cos(x)*Math.cos(y)*Math.cos(d));
        double heading=(Math.toDegrees(Math.atan2(east,north))+360)%360;
        if(Math.hypot(east,north)<1e-10||one.startsWith(two)||two.startsWith(one))heading=Double.NaN;
        return new double[]{heading,angle*6371};
    }
}
