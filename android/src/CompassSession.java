package local.relay.voice;

import java.util.HashSet;

/** A late location update belongs only to the current caller. Only directory estimates are reused during this connection. */
final class CompassSession {
    enum Action { KEEP, HIDE, SHOW }
    private final HashSet<String> seen=new HashSet<>();
    private final java.util.HashMap<String,Long> requested=new java.util.HashMap<>();
    private final java.util.HashMap<String,String> estimates=new java.util.HashMap<>();
    void remember(String call,String grid){estimates.put(call,grid);}
    String estimate(String call){return estimates.getOrDefault(call,"");}
    // Only live RX starts a turn. Directory updates and restored screens do not.
    void begin(boolean every){
        if(every){seen.clear();dismiss();}
    }
    static String endpoint(String station){
        if(!station.matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]{3,15}"))throw new IllegalArgumentException();
        // The unversioned endpoint redirects to HTTP. Use HTTPS directly.
        return "https://api.hamdb.org/v1/"+station.toLowerCase(java.util.Locale.ROOT)+"/json/Relay";
    }
    void failed(String station,long now){requested.put(station,now+60000);}
    boolean request(String station){
        return request(station,java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()),false);
    }
    boolean request(String station,long now){return request(station,now,false);}
    boolean request(String station,long now,boolean upgradeCity){
        if(!caller.equals(station)||(!upgradeCity&&seen.contains(station))||!station.matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]{3,15}"))return false;
        Long until=requested.get(station);
        if(until!=null&&now<until)return false;
        requested.put(station,Long.MAX_VALUE);
        return true;
    }
    void retry(String station){requested.remove(station);}
    private String caller="",displayed="";
    Action receive(String station,boolean report,boolean enabled,boolean usable){
        if(!enabled){dismiss();return Action.HIDE;}
        if(report&&!caller.equals(station))return Action.KEEP;
        if(!report)caller=station;
        if(!station.isEmpty()&&displayed.equals(station))return Action.KEEP;
        displayed="";
        if(station.isEmpty()||!usable||!seen.add(station))return Action.HIDE;
        displayed=station;
        return Action.SHOW;
    }
    // Compact screens put the compass over the normal caller line. Only
    // decorate the station whose grid is actually being displayed.
    String heading(String grid,String call,String first){
        if(displayed.isEmpty())return "";
        String base=displayed+" · "+grid;
        return !first.isEmpty()&&displayed.equals(call)?base+" · "+first:base;
    }
    boolean showing(String station){return !station.isEmpty()&&caller.equals(station)&&displayed.equals(station);}
    void dismiss(){caller=displayed="";}
    void reset(){estimates.clear();requested.clear();seen.clear();dismiss();}
}
