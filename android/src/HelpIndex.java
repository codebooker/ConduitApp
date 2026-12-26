package local.relay.voice;

import java.util.*;

/** Offline help. The optional third field contains search synonyms, never display text. */
final class HelpIndex {
    private static String normalize(String s){
        return s.toLowerCase(Locale.US).replaceAll("[-‐‑–—_]+","")
            .replaceAll("[^a-z0-9]+"," ").trim();
    }
    private static final class Entry {
        final String[] article;
        final String title,aliases,body;
        Entry(String[] a){
            article=a;title=normalize(a[0]);body=normalize(a[1]);
            aliases=a.length>2?normalize(a[2]):"";
        }
        int rank(String q,String[] terms){
            if(q.isEmpty())return 0;
            int score=title.equals(q)?100:title.contains(q)?20:aliases.contains(q)&&terms.length>1?14:0;
            for(String term:terms){
                if(title.contains(term))score+=8;
                else if(aliases.contains(term))score+=4;
                else if(body.contains(term))score++;
                else return -1;
            }
            return score;
        }
    }
    private final List<Entry> entries=new ArrayList<>();
    HelpIndex(String[][] articles){for(String[] a:articles)entries.add(new Entry(a));}
    List<String[]> find(String query){
        String q=normalize(query);
        String[] terms=q.split(" ");
        TreeMap<Integer,List<String[]>> groups=new TreeMap<>(Collections.reverseOrder());
        for(Entry e:entries){
            int rank=e.rank(q,terms);
            if(rank>=0)groups.computeIfAbsent(rank,k->new ArrayList<>()).add(e.article);
        }
        List<String[]> result=new ArrayList<>();
        for(List<String[]> group:groups.values())result.addAll(group);
        return result;
    }
}
