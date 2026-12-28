package local.relay.voice;

import java.io.InputStream;
import java.io.IOException;
import java.util.function.LongSupplier;

/** The helper's event loop can stall even when its process and BLE link are alive. */
final class ButtonReports {
    private final StringBuilder partial=new StringBuilder();
    private long deadline,lastStamp,lastEdge;
    private boolean ready,awaitingNeutral;
    private long lastNeutral;
    private final BleMask mask=new BleMask();
    ButtonReports(long now){deadline=now+18000;mask.tid=true;}
    interface Sink {
        void connected();
        void key(boolean down,boolean allowed,long at);
    }
    long check(long now)throws IOException{
        if(now>=deadline||mask.expired(now))throw new IOException("Button timeout · Connect & test again");
        return mask.held?Math.min(deadline-now,mask.remaining(now)):deadline-now;
    }
    // Consume only buffered data here. Native reads belong to the pipe worker.
    boolean poll(InputStream reader,long now,long helperNow,Sink sink)throws IOException{
        return poll(reader,()->now,()->helperNow,sink);
    }
    boolean poll(InputStream reader,LongSupplier uptime,LongSupplier helperClock,Sink sink)throws IOException{
        long now=uptime.getAsLong();
        check(now);
        if(reader.available()==0)return false;
        int c=reader.read();
        if(c<0)throw new IOException("Button disconnected");
        if(c>127)throw new IOException("Invalid button report");
        if(c!='\n'){
            if(partial.length()>=192)throw new IOException("Invalid button report");
            partial.append((char)c);
            return true;
        }
        String line=partial.toString();
        partial.setLength(0);
        if(line.startsWith("ERROR "))throw new IOException(line.substring(6));
        if(!ready&&line.matches("READY (FF01|FFE1)")){
            ready=true;
            deadline=now+1000;
            sink.connected();
        }else if(ready&&(line.startsWith("PULSE ")||line.startsWith("KEY "))){
            int split=line.lastIndexOf(' ');
            long stamp;
            try{stamp=Long.parseLong(line.substring(split+1));}
            catch(NumberFormatException e){throw new IOException("Invalid button timestamp");}
            // A pause between clock reads must not backdate a button event.
            // Sample only complete reports, never while waiting for a byte.
            long helperNow;
            for(int attempt=0;;attempt++){
                now=uptime.getAsLong();
                helperNow=helperClock.getAsLong();
                if(now==uptime.getAsLong())break;
                if(attempt==3)throw new IOException("Button timing unavailable · Test again");
            }
            check(now);
            long age=helperNow-stamp;
            if(stamp<=0||age<0||age>=1000)throw new IOException("Delayed button report · Test again");
            String kind=line.substring(0,split);
            if(kind.equals("PULSE"))deadline=now-age+1000;
            else{
                boolean down=kind.equals("KEY 1");
                if(!down&&!kind.equals("KEY 0"))throw new IOException("Invalid button state");
                // A release can only end a hold. Use monotonic receipt time
                // for it, but still reject reversed or stale helper reports.
                if(stamp<lastStamp){
                    if(mask.held)throw new IOException("Button reports out of order");
                    // An older neutral must not roll back the last release,
                    // or a delayed down could key after the operator let go.
                    return true;
                }
                // A helper tick cannot distinguish a delayed press from a
                // new one following release. Do not let repeats key either.
                if(down&&stamp==lastNeutral)awaitingNeutral=true;
                if(awaitingNeutral){
                    if(down||stamp<=lastNeutral){
                        lastStamp=stamp;
                        return true;
                    }
                    awaitingNeutral=false;
                }
                if(!down)lastNeutral=stamp;
                // The helper can deliver both edges in one helper tick.
                // Separate millisecond rounding can reverse them by 1 ms.
                // Only correct ordering for the mask. Keep the original
                // press age for dispatch and leave pulse deadlines alone.
                long at=mask.held&&!down?now:now-age;
                if(lastStamp!=0&&stamp>=lastStamp&&at==lastEdge-1)at=lastEdge;
                lastStamp=stamp;
                lastEdge=at;
                var edge=mask.report(new byte[]{(byte)(down?1:0)},at);
                if(edge==BleMask.Edge.LOST)throw new IOException("Button timeout");
                sink.key(down,edge==BleMask.Edge.PRESS,now-age);
            }
        }else throw new IOException("Unexpected Bluetooth report");
        return true;
    }
}
