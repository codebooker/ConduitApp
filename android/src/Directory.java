package local.relay.voice;

import java.text.Normalizer;
import java.util.*;

final class Directory {
    static String fold(String s){
        return Normalizer.normalize(s,Normalizer.Form.NFD).toLowerCase(Locale.ROOT)
            .replaceAll("\\p{M}+","").replaceAll("[^\\p{L}\\p{N}]","");
    }
    static String afterEdit(int n,String name,String search){
        if(search.trim().isEmpty()||!find(Collections.singletonList(new Item(n,name)),search).isEmpty())return search;
        if(n<0||Destination.direct(n)||Destination.homebrew(n))return Destination.target(n);
        return "BM "+n;
    }
    static String describe(int n){
        if(Destination.echoLink(n))return Destination.target(n)+"  ·  EchoLink";
        if(Destination.node(n))return Destination.target(n)+"  ·  AllStarLink Node Mode";
        if(Destination.asl(n))return Destination.target(n)+"  ·  AllStarLink";
        if(Destination.iax(n))return Destination.target(n)+"  ·  IAX Direct";
        if(Destination.nxdn(n))return Destination.target(n)+"  ·  NXDN48";
        if(Destination.p25(n))return Destination.target(n)+"  ·  IMBE";
        if(Destination.ysf(n))return Destination.target(n)+"  ·  System Fusion DN";
        if(Destination.m17(n))return Destination.target(n)+"  ·  Codec2";
        if(n<0)return Destination.target(n)+(Destination.xrf(n)?"  ·  Listen only":"  ·  D-STAR");
        if(Destination.homebrew(n))return Destination.target(n)+"  ·  Slot 2";
        return Destination.target(n)+"  ·  BrandMeister";
    }
    static final class Item {
        final int n;
        final String name,key,number;
        Item(int n,String name){
            this.n=n;this.name=name;
            number=n<0?fold(Destination.target(n)):Integer.toString(Destination.number(n));
            key=fold(name)+" "+fold(describe(n))+" "+(Destination.echoLink(n)?"echolink node":Destination.node(n)?"allstarlink registered node":Destination.asl(n)?"allstarlink asl node":Destination.iax(n)?"iax direct node":Destination.nxdn(n)?"nxdn talkgroup reflector":Destination.p25(n)?"p25 talkgroup reflector":Destination.ysf(n)?"ysf system fusion reflector":Destination.m17(n)?"m17 reflector":n<0?"dstar reflector":Destination.direct(n)?"dmr direct contact":"dmr talkgroup "+fold(Destination.network(n).label));
        }
        boolean matches(String q,String[] tokens){
            if(q.isEmpty()||key.contains(q))return true;
            for(String token:tokens)if(!key.contains(token))return false;
            return true;
        }
    }
    static List<Item> find(List<Item> items,String query){
        String q=fold(query);
        // Numbers can be shared across networks. Scope qualified searches
        // before matching names, even when a favorite has a misleading label.
        boolean bm=q.matches("(bm|brandmeister)(tg)?[0-9]+");
        boolean direct=q.matches("direct[0-9]+");
        Destination.Network scope=bm?Destination.Network.BM:null;
        for(Destination.Network network:Destination.Network.values())
            if(q.matches(network.key+"(tg)?[0-9]+"))scope=network;
        String digits=q.replaceFirst("^(?:(?:bm|brandmeister|tgif|freedmr|systemx|adn|dmr)(?:tg)?|tg|direct)(?=[0-9]+$)","");
        String[] tokens=query.trim().split("\\s+");
        for(int k=0;k<tokens.length;k++)tokens[k]=fold(tokens[k]);
        List<Item> out=new ArrayList<>();
        for(Item item:items){
            if(direct){
                if(Destination.direct(item.n)&&item.number.startsWith(digits))out.add(item);
            }else if(scope!=null){
                if(item.n>0&&!Destination.direct(item.n)&&Destination.network(item.n)==scope&&item.number.startsWith(digits))out.add(item);
            }else if(item.matches(q,tokens))out.add(item);
        }
        if(!q.isEmpty())out.sort(Comparator.comparingInt(i->i.number.equals(digits)?0:i.number.startsWith(digits)?1:2));
        return out;
    }
}
