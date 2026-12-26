package local.relay.voice;
import java.util.Locale;
final class Archive {
    static final int ALL=0,SAVED=1,DRAFTS=2;
    static boolean include(int filter,boolean saved,boolean sent){
        boolean confirmed=saved||sent;
        return filter==SAVED?confirmed:filter==DRAFTS?!confirmed:true;
    }
    static boolean participant(String peer,String mine,String speaker,String direction,String recordedBy){
        // Older recordings have no operator field. Retain their original speaker match.
        if(!recordedBy.isEmpty()&&!recordedBy.equalsIgnoreCase(mine))return false;
        if(speaker.isEmpty())return false;
        if("TX".equals(direction))return speaker.equalsIgnoreCase(mine);
        return "RX".equals(direction)&&speaker.equalsIgnoreCase(peer);
    }
    // An ID match is a hint, not a change to the recorded speaker label.
    static boolean matchingId(String ids,String received,String direction,String mine,String recordedBy,String target){
        if(!"RX".equals(direction)||mine.isEmpty()||!mine.equalsIgnoreCase(recordedBy)
            ||Destination.star(target)||ids.isEmpty()||!LoginInput.id(received))return false;
        return (" "+ids+" ").contains(" "+received+" ");
    }
    static String clipTime(long contact,long time,String duration){
        boolean sameDate=contact>0&&time>0&&contact/86400000L==time/86400000L;
        return Contact.utc(time,sameDate?"HH:mm:ss":"yyyy-MM-dd HH:mm:ss")+" UTC"+
            (duration.isEmpty()?"":"  ·  "+duration);
    }
    static boolean nearby(String target,long when,String channel,long time){
        return when>0&&time>0&&!target.isEmpty()&&target.equals(channel)&&Math.abs(time-when)<=180000;
    }
    static boolean matches(String q,String... fields){
        if(q.isEmpty())return true;
        return containsAll(index(fields),terms(q));
    }
    static String index(String... fields){return String.join(" ",fields).toLowerCase(Locale.US);}
    static String contactTags(boolean radio,String band){
        return (radio?"Radio companion":"Conduit internet")+" band="+band+"; "+Bands.label(band);
    }
    // Match complete band units. Ordinary text search for "2 m" also matches a year and "DMR".
    static String[] contactTerms(String q){
        String normalized=q.toLowerCase(Locale.US).replace('\u00a0',' ')
            .replaceAll("\\bcentimet(?:er|re)s?\\b","cm")
            .replaceAll("\\bmillimet(?:er|re)s?\\b","mm")
            .replaceAll("\\bmet(?:er|re)s?\\b","m")
            .replaceAll("(?<!\\S)([0-9]+(?:\\.[0-9]+)?)\\s*(cm|mm|m)(?!\\S)","band=$1$2;");
        return terms(normalized);
    }
    static String[] terms(String q){return q.trim().isEmpty()?new String[0]:q.trim().toLowerCase(Locale.US).split("\\s+");}
    static boolean containsAll(String all,String[] terms){
        for(String term:terms)if(!all.contains(term))return false;
        return true;
    }
    // Use indices in the original text. Case folding can change string length.
    static String excerpt(String words,String query){
        if(query.isEmpty()||words.length()<=96)return words;
        int start=words.length(),end=start;
        for(String term:query.split("\\s+")){
            if(term.isEmpty())continue;
            java.util.regex.Matcher hit=java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(term),
                java.util.regex.Pattern.CASE_INSENSITIVE|java.util.regex.Pattern.UNICODE_CASE).matcher(words);
            if(hit.find()&&hit.start()<start){start=hit.start();end=hit.end();}
        }
        int left=start==words.length()?0:Math.max(0,start-22);
        int right=Math.min(words.length(),Math.max(left+96,end));
        if(left>0&&Character.isLowSurrogate(words.charAt(left)))left--;
        if(right<words.length()&&Character.isLowSurrogate(words.charAt(right)))right++;
        return (left>0?"… ":"")+words.substring(left,right).trim()+(right<words.length()?" …":"");
    }
    static int position(int requested,int count){
        return count<=0?-1:Math.max(0,Math.min(requested,count-1));
    }
    static String duration(int seconds){
        return seconds<1?"<1 s":String.format(Locale.US,"%d:%02d",seconds/60,seconds%60);
    }
}
