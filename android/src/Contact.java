package local.relay.voice;
import java.time.*;
import java.time.format.*;
import java.util.Locale;
final class Contact {
    private static final java.util.regex.Pattern CALL_FORMAT=java.util.regex.Pattern.compile("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9/]{3,15}");
    static final long DUPLICATE_WINDOW=600000L;
    static final long WINDOW=180000;
    static String apart(long a,long b){
        long seconds=Math.abs(a/1000-b/1000);
        if(seconds==0)return "Same second";
        if(seconds<60)return seconds+(seconds==1?" second apart":" seconds apart");
        long minutes=seconds/60;
        return minutes+" min"+(seconds%60==0?"":" "+seconds%60+" sec")+" apart";
    }
    static boolean duplicate(String local,String remote,String channel,boolean radio,long when,
                             String mine,String peer,String target,boolean viaRadio,long time){
        return time>0&&when>0&&Math.abs(when-time)<DUPLICATE_WINDOW&&channel.equals(target)&&radio==viaRadio
            &&StationHistory.key(local,remote).equals(StationHistory.key(mine,peer));
    }
    static boolean match(String station,String caller,String here,String there,long delta){
        return here.equals(there)&&!caller.isEmpty()&&!station.equals(caller)&&delta>=0&&delta<=WINDOW;
    }
    static String utc(long when,String pattern){
        return DateTimeFormatter.ofPattern(pattern,Locale.US).withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(when));
    }
    static boolean valid(String s){
        return CALL_FORMAT.matcher(s).matches();
    }
    static String tag(String name,String value){return "<"+name+":"+value.length()+">"+value;}
    private static String comment(String target,boolean radio){
        if(radio)return "Logged by Relay radio companion - "+target;
        String label=target;
        if(target.matches("(REF|XRF|DCS)[0-9]{3} ?[A-Z]"))label="D-Star "+target.replace(" ","");
        else if(target.startsWith("TG "))label="BM "+target;
        else if(target.startsWith("EL "))label="EchoLink "+target.substring(3);
        else label=target.replaceFirst("^(TGIF|FreeDMR|System X|ADN) ([0-9]+)$","$1 TG $2");
        if(label.matches("(BM|BrandMeister|TGIF|FreeDMR|System X|ADN|Direct|Private|PC) .+"))
            label="DMR "+label;
        return "Conduit Radio App | "+label;
    }
    static String adif(String local,String remote,String target,long time,String band){
        return adif(local,remote,target,time,band,false);
    }
    static String adif(String local,String remote,String target,long time,String band,boolean radio){
        if(!valid(local)||!valid(remote)||local.equals(remote)||!band.matches("([0-9]+(\\.[0-9]+)?(M|CM|MM))?"))
            throw new IllegalArgumentException("Check call signs and band");
        return tag("CALL",remote)+tag("STATION_CALLSIGN",local)+tag("QSO_DATE",utc(time,"yyyyMMdd"))+
            tag("TIME_ON",utc(time,"HHmmss"))+tag("MODE","DIGITALVOICE")+(Destination.echoLink(target)||Destination.node(target)||Destination.asl(target)||Destination.iax(target)||Destination.nxdn(target)||Destination.p25(target)?"":tag("SUBMODE",Destination.mode(target)))+
            (band.isEmpty()?"":tag("BAND",band))+tag("COMMENT",comment(target,radio))+"<EOR>";
    }
}
