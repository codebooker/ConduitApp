package local.relay.voice;
import java.util.*;

/** Saved exchanges only. Keep portable suffixes and different local identities distinct. */
final class StationHistory {
    static final class Summary {
        int count;
        long latest;
    }
    private final Map<String,Summary> stations=new HashMap<>();
    static String key(String mine,String peer){
        return mine.trim().toUpperCase(Locale.ROOT)+"\n"+peer.trim().toUpperCase(Locale.ROOT);
    }
    static boolean includes(String mine,String peer,String local,String remote,boolean saved,boolean sent){
        return (saved||sent)&&!peer.trim().isEmpty()&&!mine.trim().isEmpty()&&key(mine,peer).equals(key(local,remote));
    }
    static String compassStation(boolean enabled,String operator,String mine,String peer,boolean saved){
        String call=peer.trim().toUpperCase(Locale.ROOT);
        return enabled&&saved&&Contact.valid(call)&&!operator.isEmpty()&&mine.equalsIgnoreCase(operator)
            &&!call.equalsIgnoreCase(operator)?call:"";
    }
    void add(String mine,String peer,long time,boolean saved,boolean sent){
        if(!includes(mine,peer,mine,peer,saved,sent))return;
        Summary s=stations.computeIfAbsent(key(mine,peer),k->new Summary());
        s.count++;s.latest=Math.max(time,s.latest);
    }
    Summary find(String mine,String peer){return stations.get(key(mine,peer));}
}
