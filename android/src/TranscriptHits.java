package local.relay.voice;

import java.util.*;
import java.util.regex.*;

/** Literal matches in the displayed text, in conversation order. */
final class TranscriptHits {
    static final class Hit {
        final int row,start,end,index;
        final String id;
        Hit(String key,int r,int s,int e,int i){id=key;index=i;row=r;start=s;end=e;}
    }
    private final Pattern pattern;
    private final List<Hit> all=new ArrayList<>();
    private final Map<Integer,List<Hit>> groups=new HashMap<>();
    private int active;
    TranscriptHits(String query){
        String[] terms=Archive.terms(query);
        Arrays.sort(terms,(a,b)->Integer.compare(b.length(),a.length()));
        StringJoiner literals=new StringJoiner("|");
        for(String term:new LinkedHashSet<>(Arrays.asList(terms)))literals.add(Pattern.quote(term));
        pattern=terms.length==0?null:Pattern.compile(literals.toString(),Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE);
    }
    void add(String id,int row,String text){
        if(pattern==null)return;
        Matcher matcher=pattern.matcher(text);
        while(matcher.find()){
            Hit hit=new Hit(id,row,matcher.start(),matcher.end(),all.size());
            all.add(hit);
            groups.computeIfAbsent(row,k->new ArrayList<>()).add(hit);
        }
    }
    List<Hit> row(int row){return groups.getOrDefault(row,Collections.emptyList());}
    int count(){return all.size();}
    int number(){return all.isEmpty()?0:active+1;}
    Hit current(){return all.isEmpty()?null:all.get(active);}
    // A newly transcribed clip can insert hits ahead of the one being read.
    void resume(Hit previous){
        if(previous==null||all.isEmpty())return;
        int distance=Integer.MAX_VALUE;
        for(Hit candidate:all){
            if(!candidate.id.equals(previous.id))continue;
            int gap=Math.abs(previous.start-candidate.start);
            if(gap<distance){active=candidate.index;distance=gap;}
            if(gap==0)return;
        }
        if(distance==Integer.MAX_VALUE)active=Math.min(previous.index,all.size()-1);
    }
    void step(int delta){if(!all.isEmpty())active=Math.floorMod(active+delta,all.size());}
}
