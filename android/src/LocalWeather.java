package local.relay.voice;

import java.util.Locale;

/** In-memory estimate tied to the rounded location sent to the provider. */
final class LocalWeather {
    static final long MINUTE=60000L;
    // Main thread only. A position change invalidates the displayed
    // estimate immediately, but does not free a running network worker.
    static final class Requests {
        private String last="";
        private long earliest,retry;
        private boolean active;
        boolean start(String here,long elapsed){
            if(active||here.isEmpty()||elapsed<earliest||here.equals(last)&&elapsed<retry)return false;
            active=true;
            last=here;
            earliest=elapsed+MINUTE;
            retry=elapsed+2*MINUTE;
            return true;
        }
        boolean waiting(String here,long elapsed){
            return !here.isEmpty()&&(active||!here.equals(last)&&elapsed<earliest);
        }
        void finish(boolean accepted,long elapsed){
            active=false;
            if(accepted)retry=elapsed+15*MINUTE;
        }
        void forget(){last="";retry=0;}
    }
    final String area;
    final double celsius;
    final long observed;
    final java.util.TimeZone zone;
    LocalWeather(String area,double celsius,long observed){this(area,celsius,observed,"");}
    LocalWeather(String area,double celsius,long observed,String id){
        java.util.TimeZone found=java.util.TimeZone.getTimeZone(id);
        zone=found.getID().equals(id)?found:null;
        this.area=area;this.celsius=celsius;this.observed=observed;
    }
    static String area(double lat,double lon){
        if(!(Math.abs(lat)<=90&&Math.abs(lon)<=180))throw new IllegalArgumentException();
        return String.format(Locale.ROOT,"latitude=%.2f&longitude=%.2f",lat,lon);
    }
    boolean fresh(String here,long now){
        return area.equals(here)&&celsius>=-100&&celsius<=70
            &&observed>=now-40*MINUTE&&observed<=now+2*MINUTE;
    }
    String degrees(boolean fahrenheit){
        return Math.round(fahrenheit?celsius*1.8+32:celsius)+(fahrenheit?"°F":"°C");
    }
}
