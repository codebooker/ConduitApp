package local.relay.voice;
import java.util.*;
/** Volatile activity for the current radio session. No recordings or network requests. */
final class Heard {
    static final class Entry {
        final String call,target,id,ids;
        final long time;
        boolean matchesSaved(boolean saved,String station,String destination,long when,String numbers){
            return saved&&call.equals(station)&&target.equals(destination)&&time==when&&ids.equals(numbers);
        }
        List<Integer> unsavedDirects(Map<Integer,String> saved,String station,int localId){
            List<Integer> result=new ArrayList<>();
            if(!(target.startsWith("TG ")||target.startsWith("Direct "))||call.equalsIgnoreCase(station))return result;
            for(String raw:ids.split(" ")){
                if(!LoginInput.id(raw))continue;
                int direct=Destination.PRIVATE+Integer.parseInt(raw);
                if(!Destination.self(direct,localId)&&!saved.containsKey(direct))result.add(direct);
            }
            return result;
        }
        Entry(String call,String target,long time,String ids){
            this.ids=ids;this.id=ids.isEmpty()?"":ids.substring(0,7);
            this.call=call;this.target=target;this.time=time;
        }
    }
    final List<Entry> rows=new ArrayList<>();
    void add(String call,String target,long time){add(call,target,time,DmrIdentity.id(target,call,""));}
    void add(String call,String target,long time,String id){
        if(call.isEmpty()||target.isEmpty())return;
        String previous="";
        for(Iterator<Entry> iter=rows.iterator();iter.hasNext();){
            Entry e=iter.next();
            if(call.equals(e.call)&&target.equals(e.target)){
                previous=e.ids;iter.remove();break;
            }
        }
        rows.add(0,new Entry(call,target,time,DmrIdentity.ids(target,"",id,previous)));
        if(rows.size()>30)rows.remove(30);
    }
    void resolve(String number,String name){
        List<Entry> copy=new ArrayList<>(rows);
        rows.clear();Collections.reverse(copy);
        for(Entry e:copy)add(e.call.equals(number)&&number.equals(e.id)?name:e.call,e.target,e.time,e.ids);
    }
}
