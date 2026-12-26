package local.relay.voice;

import java.util.*;

/** After publication, the UI thread records changed rows until the next snapshot. */
final class ExchangeIndex {
    private static final class Entry {
        final String id;
        final long time;
        Entry(String id,long time){this.id=id;this.time=time;}
    }
    private final Map<String,List<Entry>> saved=new HashMap<>(),drafts=new HashMap<>();
    private final Set<String> changed=new HashSet<>();
    private boolean invalid;
    void changed(String id){
        if(id==null){invalid=true;changed.clear();}
        else if(!invalid)changed.add(id);
    }
    boolean usable(){return !invalid;}
    Iterable<String> updates(){return changed;}
    private static String key(String mine,String peer,String target,boolean radio){
        return StationHistory.key(mine,peer)+"\n"+target+"\n"+radio;
    }
    void add(String id,String mine,String peer,String target,boolean radio,long time,boolean logged){
        if(id.isEmpty()||peer.isEmpty()||time<=0)return;
        (logged?saved:drafts).computeIfAbsent(key(mine,peer,target,radio),k->new ArrayList<>()).add(new Entry(id,time));
    }
    private static String newest(List<Entry> entries,long time){
        Entry best=null;
        if(entries!=null)for(Entry e:entries){
            if(Math.abs(time-e.time)<Contact.DUPLICATE_WINDOW&&(best==null||e.time>best.time))best=e;
        }
        return best==null?"":best.id;
    }
    String repeat(String mine,String peer,String target,boolean radio,long time){
        if(time<=0)return "";
        String k=key(mine,peer,target,radio);
        String found=newest(saved.get(k),time);
        return found.isEmpty()?newest(drafts.get(k),time):found;
    }
    static boolean nearer(String candidate,long delta,String best,long distance){
        return delta<distance||delta==distance&&!best.isEmpty()&&candidate.compareTo(best)<0;
    }
    String closest(String exclude,String mine,String peer,String target,boolean radio,long time){
        List<Entry> entries=saved.get(key(mine,peer,target,radio));
        if(entries==null||time<=0)return "";
        String best="";
        long distance=Contact.DUPLICATE_WINDOW;
        for(Entry e:entries){
            long delta=Math.abs(e.time-time);
            if(!e.id.equals(exclude)&&!changed.contains(e.id)&&nearer(e.id,delta,best,distance)){best=e.id;distance=delta;}
        }
        return best;
    }
}
