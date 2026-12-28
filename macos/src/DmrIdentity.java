package local.relay.voice;

import java.util.Map;

/** A received ID belongs to the original call, independent of its display label. */
final class DmrIdentity {
    static String id(String target,String peer,String recorded){
        if(Destination.star(target))return "";
        if(LoginInput.id(recorded))return recorded;
        return LoginInput.id(peer)?peer:"";
    }
    // Space-separated, in observation order. Keep the single-ID field readable by older builds.
    static String ids(String target,String primary,String... additional){
        if(Destination.star(target))return "";
        java.util.Set<String> seen=new java.util.LinkedHashSet<>();
        if(LoginInput.id(primary))seen.add(primary);
        for(String values:additional){
            if(values.isEmpty())continue;
            for(String value:values.split(" "))if(LoginInput.id(value))seen.add(value);
        }
        return String.join(" ",seen);
    }
    static String label(String ids){
        return ids.isEmpty()?"":(ids.contains(" ")?"IDs ":"ID ")+ids.replace(" ",", ");
    }
    static String display(String peer,String target,Map<Integer,String> names,String cached){
        if(!LoginInput.id(peer)||Destination.star(target))return peer;
        String direct=names.get(Integer.parseInt(peer)+Destination.PRIVATE);
        if(direct!=null&&Contact.valid(direct))return direct;
        return cached!=null&&Contact.valid(cached)?cached:peer;
    }
    static boolean mayResolve(String number,String target,String peer,String recorded){
        return LoginInput.id(number)&&number.equals(peer)&&number.equals(id(target,peer,recorded));
    }
}
