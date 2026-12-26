package local.relay.voice;

import java.io.IOException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.DateTimeException;

/** One gate per HTTP service, shared across the activity and foreground worker. */
final class AslBackoff {
    private final String message;
    private long until;
    AslBackoff(String message){this.message=message;}

    synchronized long remainingSeconds(long elapsed){
        return elapsed>=until?0:1+(until-elapsed-1)/1000;
    }
    synchronized void check(long elapsed)throws IOException{
        if(elapsed<until)throw new IOException(message);
    }
    // Convert HTTP dates only once. Later clock changes and deep sleep
    // must not restart the wait. Never copy server text to the UI.
    private static long duration(String value,long wall){
        if(value!=null){
            String text=value.trim();
            try{
                if(text.matches("[0-9]+"))return Math.multiplyExact(Long.parseLong(text),1000L);
                long deadline=ZonedDateTime.parse(text,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                return Math.max(0,Math.subtractExact(deadline,wall));
            }catch(DateTimeException|NumberFormatException|ArithmeticException invalid){
                // An unusable hint gets the same pause as a bare 429.
            }
        }
        return 60000;
    }
    synchronized void response(int status,String header,long elapsed,long wall)throws IOException{
        if(status!=429&&(header==null||!temporary(status)))return;
        long delay=duration(header,wall);
        until=Math.max(until,elapsed+Math.min(delay,Long.MAX_VALUE-elapsed));
        throw new IOException(message);
    }
    static boolean temporary(int status){
        return status==408||status==502||status==503||status==504;
    }
}
