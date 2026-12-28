package local.relay.voice;

import java.util.*;
import org.json.JSONObject;

final class LogSync {
    record Result(List<JSONObject> incoming,Set<String> matched,int sent,int conflicts,Set<String> review){}
    // Finish reading all pages before permitting any writes. Never upload an imported row.
    static Result run(WrlApi.Request api,String call,String book,List<JSONObject> local,boolean all)throws Exception{
        var known=new HashSet<String>();var ids=new HashSet<String>();
        var ambiguous=new HashSet<String>();var remote=new LinkedHashMap<String,JSONObject>();
        var hints=new WrlMatches();
        WrlApi.pages(api,"contacts?limit=100&logbookId="+UUID.fromString(book),row->{
            var item=WrlContact.parse(row,call,book);
            if(item==null){hints.add(row,call,book);return;}
            String id=item.getString("id");
            if(!ids.add(id))ambiguous.add(id);
            known.add(StationCopy.key(item));remote.put(id,item);
        });
        var existing=new HashSet<String>();var keys=new HashSet<String>();
        var review=new HashSet<String>();var matched=new HashSet<String>();int sent=0,conflicts=ambiguous.size();
        for(var item:local){
            String id=item.getString("id"),key=StationCopy.key(item);
            existing.add(id);keys.add(key);
            if(!WrlContact.eligible(item,call))continue;
            if(known.contains(key)){matched.add(id);continue;}
            if(!all||item.optBoolean("imported")||item.optBoolean("fromWRL"))continue;
            if(ids.contains(id)||hints.possible(item)){review.add(id);conflicts++;continue;}
            if(WrlApi.push(api,item,book)){known.add(key);matched.add(id);sent++;}else{review.add(id);conflicts++;}
        }
        var incoming=new ArrayList<JSONObject>();
        for(var entry:remote.entrySet()){
            String id=entry.getKey();var item=entry.getValue();
            if(ambiguous.contains(id)||existing.contains(id)||!keys.add(StationCopy.key(item)))continue;
            if(item.getString("target").contains("<")||item.getString("target").contains(">"))continue;
            incoming.add(item.put("fromWRL",true));
        }
        return new Result(incoming,matched,sent,conflicts,review);
    }
}
