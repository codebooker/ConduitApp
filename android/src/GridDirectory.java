package local.relay.voice;

import java.util.*;

/** Read only explicitly saved station locations. Skip incomplete preference entries. */
final class GridDirectory {
    final SortedMap<String,String> stations=new TreeMap<>();
    GridDirectory(Map<String,?> prefs){
        for(Map.Entry<String,?> entry:prefs.entrySet()){
            String key=entry.getKey();
            if(key==null||!key.startsWith("grid.")||!(entry.getValue() instanceof String))continue;
            String station=key.substring(5),grid=(String)entry.getValue();
            if(Contact.valid(station)&&Bearing.valid(grid))stations.put(station,grid);
        }
    }
    List<String> find(String text){
        String query=text.trim().toUpperCase(Locale.ROOT);
        List<String> result=new ArrayList<>();
        for(Map.Entry<String,String> entry:stations.entrySet()){
            String call=entry.getKey();
            if(call.equals(query))result.add(0,call);
            else if(call.contains(query)||entry.getValue().contains(query))result.add(call);
        }
        return result;
    }
}
